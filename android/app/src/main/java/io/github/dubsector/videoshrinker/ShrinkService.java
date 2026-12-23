package io.github.dubsector.videoshrinker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;

import androidx.annotation.OptIn;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.FileProvider;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.FrameDropEffect;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.AudioEncoderSettings;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.EncoderUtil;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Shrinks one video on the phone itself (Media3 Transformer, the phone's own
 * encoders) inside a foreground service, so it keeps going when the app is
 * in the background or the screen is locked. The web app can't do that:
 * Android and Chrome pause or throw away a page that isn't on screen, so a
 * shrink there only finishes once the user comes back to it.
 *
 * A progress notification shows how far it is, with a Cancel button, and a
 * "Your video is ready" notification follows with the before and after
 * sizes. The result is saved to Movies/Video Shrinker.
 *
 * The size maths (ShrinkPlan) follows the web app's: a first pass aimed just
 * under the target, then up to three corrective passes when it lands over,
 * the last ones with a smaller picture.
 *
 * Encoder settings, effects and EncoderUtil are Media3 "unstable" APIs,
 * which may change between Media3 versions; check this file when updating.
 */
@OptIn(markerClass = UnstableApi.class)
public class ShrinkService extends Service {

    static final String EXTRA_TARGET_MB = "targetMb";
    static final String EXTRA_NAME = "name";
    private static final String ACTION_CANCEL = "io.github.dubsector.videoshrinker.CANCEL_SHRINK";

    private static final String CHANNEL_PROGRESS = "shrink_progress";
    private static final String CHANNEL_DONE = "shrink_done";
    private static final int PROGRESS_ID = 1;
    private static final int DONE_ID = 2;
    private static final long MB = 1024 * 1024;
    private static final int MAX_PASSES = 4;
    private static final String WORK_DIR = "shrink";

    /** Whether a shrink is running, so a second one isn't started on top of it. */
    static volatile boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean cancelled;
    private PowerManager.WakeLock wakeLock;
    private Transformer transformer;
    private NotificationCompat.Builder progress;

    // The job, filled in once the video is copied and read.
    private String name;
    private long targetBytes;
    private File input;
    private long inputBytes;
    private double durationSeconds;
    private int width;
    private int height;
    private double sourceFps;
    private boolean hasAudio;
    private boolean copyAudio;
    private int copiedAudioBitrate;
    private boolean hevc;

    // The current pass.
    private int pass;
    private ShrinkPlan.Bitrates bitrates;
    private ShrinkPlan.Geometry geometry;
    private long passStarted;
    private File best;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
            cancel();
            return START_NOT_STICKY;
        }
        if (running || intent == null || intent.getData() == null) {
            // Already busy with one: the screen that started this said so.
            if (!running) stopSelf(startId);
            return START_NOT_STICKY;
        }
        running = true;
        createChannels();
        progress = new NotificationCompat.Builder(this, CHANNEL_PROGRESS)
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setColor(0xFF5865F2)
                .setContentTitle(getString(R.string.shrinkProgressTitle))
                .setContentText(getString(R.string.shrinkPreparing))
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openAppIntent())
                .addAction(0, getString(android.R.string.cancel), cancelIntent());
        int type = 0;
        if (Build.VERSION.SDK_INT >= 35) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING;
        } else if (Build.VERSION.SDK_INT >= 29) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        }
        ServiceCompat.startForeground(this, PROGRESS_ID, progress.build(), type);

        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videoshrinker:shrink");
        wakeLock.acquire(6 * 60 * 60 * 1000L);

        name = intent.getStringExtra(EXTRA_NAME);
        if (name == null || name.isEmpty()) name = "video";
        targetBytes = Math.max(1, intent.getIntExtra(EXTRA_TARGET_MB, 20)) * MB;
        final Uri source = intent.getData();
        new Thread(() -> {
            try {
                prepare(source);
                main.post(this::firstPass);
            } catch (Exception e) {
                main.post(() -> fail(e));
            }
        }, "shrink-prepare").start();
        return START_NOT_STICKY;
    }

    /** Copies the video in (cloud-backed files download now) and reads what's in it. */
    private void prepare(Uri source) throws IOException {
        File dir = new File(getCacheDir(), WORK_DIR);
        deleteContents(dir);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Could not create the work folder");
        input = new File(dir, "input");
        try (InputStream is = getContentResolver().openInputStream(source);
                OutputStream os = new FileOutputStream(input)) {
            if (is == null) throw new IOException(getString(R.string.shrinkNoData));
            byte[] buffer = new byte[256 * 1024];
            int read;
            while ((read = is.read(buffer)) != -1) {
                if (cancelled) throw new IOException("Cancelled");
                os.write(buffer, 0, read);
            }
        }
        inputBytes = input.length();
        if (inputBytes == 0) throw new IOException(getString(R.string.shrinkNoData));

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(input.getPath());
            durationSeconds = parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)) / 1000.0;
            width = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            height = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Older versions declare an IOException here.
            }
        }

        String audioMime = null;
        int audioBitrate = 0;
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(input.getPath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    sourceFps = readFrameRate(format);
                    if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) width = format.getInteger(MediaFormat.KEY_WIDTH);
                    if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) height = format.getInteger(MediaFormat.KEY_HEIGHT);
                    if (durationSeconds <= 0 && format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationSeconds = format.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0;
                    }
                } else if (mime.startsWith("audio/") && audioMime == null) {
                    audioMime = mime;
                    if (format.containsKey(MediaFormat.KEY_BIT_RATE)) audioBitrate = format.getInteger(MediaFormat.KEY_BIT_RATE);
                }
            }
        } finally {
            extractor.release();
        }
        if (durationSeconds <= 0 || width <= 0 || height <= 0) {
            throw new IOException(getString(R.string.shrinkNotVideo));
        }
        hasAudio = audioMime != null;
        hevc = !EncoderUtil.getSupportedEncoders(MimeTypes.VIDEO_H265).isEmpty();

        ShrinkPlan.Bitrates plan = ShrinkPlan.planBitrates(durationSeconds, targetBytes, hasAudio, ShrinkPlan.FIRST_PASS_MARGIN);
        // As on the web: AAC sound that fits the budget is copied as it is
        // (no quality lost, nothing to encode); anything else is encoded.
        copyAudio = hasAudio && MimeTypes.AUDIO_AAC.equals(audioMime)
                && audioBitrate > 0 && audioBitrate <= plan.audio * 1.1;
        copiedAudioBitrate = copyAudio ? audioBitrate : 0;
        bitrates = planFor(ShrinkPlan.FIRST_PASS_MARGIN);
        geometry = ShrinkPlan.planGeometry(width, height, sourceFps, bitrates.video, hevc);
    }

    private ShrinkPlan.Bitrates planFor(double margin) {
        if (copyAudio) {
            double total = targetBytes * 8.0 * margin / durationSeconds;
            int video = (int) Math.max(ShrinkPlan.MIN_VIDEO_BITRATE, Math.round(total - copiedAudioBitrate));
            return new ShrinkPlan.Bitrates(video, copiedAudioBitrate);
        }
        return ShrinkPlan.planBitrates(durationSeconds, targetBytes, hasAudio, margin);
    }

    private void firstPass() {
        if (cancelled) return;
        pass = 0;
        runPass(false);
    }

    private void runPass(boolean constantBitrate) {
        if (cancelled) return;
        File out = new File(new File(getCacheDir(), WORK_DIR), "pass" + pass + ".mp4");
        out.delete();

        VideoEncoderSettings.Builder video = new VideoEncoderSettings.Builder().setBitrate(bitrates.video);
        String videoMime = hevc ? MimeTypes.VIDEO_H265 : MimeTypes.VIDEO_H264;
        if (constantBitrate && supportsConstantBitrate(videoMime)) {
            video.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        }
        DefaultEncoderFactory.Builder encoders = new DefaultEncoderFactory.Builder(this)
                .setRequestedVideoEncoderSettings(video.build())
                .setEnableFallback(true);
        // Asking for audio settings is what makes Transformer encode the
        // sound; without them it copies it across.
        if (hasAudio && !copyAudio) {
            encoders.setRequestedAudioEncoderSettings(
                    new AudioEncoderSettings.Builder().setBitrate(bitrates.audio).build());
        }

        List<Effect> effects = new ArrayList<>();
        if (geometry.frameRate > 0) effects.add(FrameDropEffect.createDefaultFrameDropEffect((float) geometry.frameRate));
        if (geometry.shortSide > 0) effects.add(Presentation.createForShortSide(geometry.shortSide));
        EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                .setEffects(new Effects(Collections.emptyList(), effects))
                .build();

        transformer = new Transformer.Builder(this)
                .setVideoMimeType(videoMime)
                .setEncoderFactory(encoders.build())
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition composition, ExportResult result) {
                        passDone(out, result);
                    }

                    @Override
                    public void onError(Composition composition, ExportResult result, ExportException e) {
                        fail(e);
                    }
                })
                .build();
        passStarted = SystemClock.elapsedRealtime();
        transformer.start(item, out.getPath());
        main.postDelayed(pollProgress, 1000);
    }

    private final Runnable pollProgress = new Runnable() {
        @Override
        public void run() {
            if (cancelled || transformer == null) return;
            ProgressHolder holder = new ProgressHolder();
            if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                int percent = holder.progress;
                String text = pass == 0
                        ? getString(R.string.shrinkPercent, percent)
                        : getString(R.string.shrinkPercentRetry, percent, pass + 1);
                long elapsed = SystemClock.elapsedRealtime() - passStarted;
                if (percent >= 3) {
                    long left = elapsed * (100 - percent) / percent / 1000;
                    text += " · " + (left < 55
                            ? getString(R.string.shrinkSecondsLeft, Math.max(5, Math.round(left / 5f) * 5))
                            : getString(R.string.shrinkMinutesLeft, Math.round(left / 60f)));
                }
                progress.setContentText(text).setProgress(100, percent, false);
                notifyProgress();
            }
            main.postDelayed(this, 1000);
        }
    };

    private void passDone(File out, ExportResult result) {
        main.removeCallbacks(pollProgress);
        transformer = null;
        if (cancelled) return;
        long size = out.length();
        if (best == null || size < best.length()) {
            if (best != null) best.delete();
            best = out;
        } else {
            out.delete();
        }
        if (size <= targetBytes || pass + 1 >= MAX_PASSES) {
            finishWith(best);
            return;
        }
        // Over the target: aim lower by how far off it landed. Once the
        // bitrate is at its floor, or on the last passes, the picture gets
        // smaller too, since past a point an encoder can't go lower for a
        // given picture size.
        int audio = result.averageAudioBitrate > 0 ? result.averageAudioBitrate : bitrates.audio;
        double margin = ShrinkPlan.refinedPassMargin(pass);
        int nextVideo = ShrinkPlan.refineVideoBitrate(bitrates.video, audio, size, durationSeconds, targetBytes, margin);
        boolean stepDown = nextVideo <= ShrinkPlan.MIN_VIDEO_BITRATE || pass >= 2;
        if (stepDown) {
            ShrinkPlan.Geometry smaller = ShrinkPlan.stepDown(geometry, width, height, sourceFps);
            if (smaller == null) {
                finishWith(best);
                return;
            }
            geometry = smaller;
            nextVideo = ShrinkPlan.refineVideoBitrate(bitrates.video, audio, size, durationSeconds,
                    targetBytes, ShrinkPlan.LAST_RESORT_MARGIN);
        }
        bitrates = new ShrinkPlan.Bitrates(nextVideo, bitrates.audio);
        pass++;
        runPass(true);
    }

    private void finishWith(File result) {
        progress.setContentText(getString(R.string.shrinkSaving)).setProgress(0, 0, true);
        notifyProgress();
        final long size = result.length();
        new Thread(() -> {
            try {
                Uri saved = save(result);
                main.post(() -> {
                    showDone(saved, size);
                    stop();
                });
            } catch (Exception e) {
                main.post(() -> fail(e));
            }
        }, "shrink-save").start();
    }

    /** Saves the result to Movies/Video Shrinker, returning a Uri other apps can be given. */
    private Uri save(File result) throws IOException {
        String outName = shrunkName(name);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, outName);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Video Shrinker");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri == null) throw new IOException(getString(R.string.shrinkSaveFailed));
            try (InputStream in = new FileInputStream(result); OutputStream os = resolver.openOutputStream(uri)) {
                if (os == null) throw new IOException(getString(R.string.shrinkSaveFailed));
                copy(in, os);
            } catch (IOException e) {
                resolver.delete(uri, null, null);
                throw e;
            }
            values.clear();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            result.delete();
            return uri;
        }
        // Before Android 10 the shared Movies folder needs a storage
        // permission, so the video stays in the app's own Movies folder.
        File dir = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Video Shrinker");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(getString(R.string.shrinkSaveFailed));
        File out = new File(dir, outName);
        try (InputStream in = new FileInputStream(result); OutputStream os = new FileOutputStream(out)) {
            copy(in, os);
        }
        result.delete();
        return FileProvider.getUriForFile(this, getString(R.string.providerAuthority), out);
    }

    /** As the web app names downloads: clip.mov becomes clip-shrunk.mp4. */
    static String shrunkName(String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base + "-shrunk.mp4";
    }

    private void showDone(Uri saved, long size) {
        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(saved, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("video/mp4")
                .putExtra(Intent.EXTRA_STREAM, saved)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent share = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        String text = formatMb(inputBytes) + " → " + formatMb(size);
        if (size > targetBytes) text += " · " + getString(R.string.shrinkOverTarget, targetBytes / MB);
        Notification done = new NotificationCompat.Builder(this, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setColor(0xFF5865F2)
                .setContentTitle(getString(R.string.shrinkDoneTitle))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(this, 1, view, flags))
                .addAction(0, getString(R.string.shrinkShare), PendingIntent.getActivity(this, 2, share, flags))
                .build();
        notifyManager().notify(DONE_ID, done);
    }

    private void fail(Exception e) {
        main.removeCallbacks(pollProgress);
        if (cancelled) return;
        String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        Notification failed = new NotificationCompat.Builder(this, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setColor(0xFF5865F2)
                .setContentTitle(getString(R.string.shrinkFailedTitle))
                .setContentText(message)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .build();
        notifyManager().notify(DONE_ID, failed);
        stop();
    }

    private void cancel() {
        cancelled = true;
        main.removeCallbacks(pollProgress);
        if (transformer != null) {
            transformer.cancel();
            transformer = null;
        }
        stop();
    }

    // Android 15+ stops a media-processing service after six hours in a day.
    @Override
    public void onTimeout(int startId, int fgsType) {
        fail(new IOException(getString(R.string.shrinkTimedOut)));
    }

    private void stop() {
        running = false;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        new Thread(() -> {
            File dir = new File(getCacheDir(), WORK_DIR);
            File[] children = dir.listFiles();
            if (children != null) {
                for (File child : children) {
                    // The result is moved out before this runs; anything left is scratch.
                    child.delete();
                }
            }
        }, "shrink-clean").start();
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (running) cancel();
        super.onDestroy();
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_PROGRESS,
                getString(R.string.shrinkChannelProgress), NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_DONE,
                getString(R.string.shrinkChannelDone), NotificationManager.IMPORTANCE_DEFAULT));
    }

    private void notifyProgress() {
        if (running && !cancelled) notifyManager().notify(PROGRESS_ID, progress.build());
    }

    private NotificationManager notifyManager() {
        return (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private PendingIntent openAppIntent() {
        Intent open = new Intent(this, LauncherActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent cancelIntent() {
        Intent cancel = new Intent(this, ShrinkService.class).setAction(ACTION_CANCEL);
        return PendingIntent.getService(this, 0, cancel, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static boolean supportsConstantBitrate(String mime) {
        for (MediaCodecInfo info : EncoderUtil.getSupportedEncoders(mime)) {
            if (EncoderUtil.isBitrateModeSupported(info, mime, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                return true;
            }
        }
        return false;
    }

    private static double readFrameRate(MediaFormat format) {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0;
        try {
            return format.getInteger(MediaFormat.KEY_FRAME_RATE);
        } catch (ClassCastException e) {
            try {
                return format.getFloat(MediaFormat.KEY_FRAME_RATE);
            } catch (ClassCastException ignored) {
                return 0;
            }
        }
    }

    private static long parseLong(String value) {
        if (value == null) return 0;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String formatMb(long bytes) {
        return String.format(Locale.getDefault(), "%.1f MB", bytes / (double) MB);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[256 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
    }

    private static void deleteContents(File dir) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) child.delete();
    }
}
