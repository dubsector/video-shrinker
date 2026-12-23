package io.github.dubsector.videoshrinker;

/**
 * Size maths for shrinking on the phone, kept in step with the web app's
 * src/lib/bitrate.ts so both give about the same result for the same video
 * and target. Change both together.
 */
final class ShrinkPlan {

    static final int MIN_VIDEO_BITRATE = 100_000;
    private static final int[] AUDIO_BITRATE_CANDIDATES = {128_000, 96_000, 64_000, 32_000};

    // The first pass is a guess (what an encoder is asked for and what it
    // produces differ), so it aims a little under the target.
    static final double FIRST_PASS_MARGIN = 0.93;
    // Corrective passes after an overshoot aim lower each time.
    private static final double[] REFINED_PASS_MARGINS = {0.97, 0.93};
    // A pass that also makes the picture smaller aims lower still.
    static final double LAST_RESORT_MARGIN = 0.88;

    private static final int[] SHORT_SIDE_LADDER = {2160, 1440, 1080, 720, 540, 480, 360};
    private static final int LAST_RESORT_SHORT_SIDE = 240;
    private static final double MAX_FRAME_RATE = 60;
    private static final double MIN_FRAME_RATE_TO_HALVE = 48;
    private static final double MIN_LAST_RESORT_FRAME_RATE = 12;

    private ShrinkPlan() {}

    static double refinedPassMargin(int pass) {
        return REFINED_PASS_MARGINS[Math.min(pass, REFINED_PASS_MARGINS.length - 1)];
    }

    /** Video and audio bitrates, in bits per second. Audio 0 means no sound. */
    static final class Bitrates {
        final int video;
        final int audio;

        Bitrates(int video, int audio) {
            this.video = video;
            this.audio = audio;
        }
    }

    /** As planBitrates in bitrate.ts: sound steps down before the picture starves. */
    static Bitrates planBitrates(double durationSeconds, long targetBytes, boolean hasAudio, double margin) {
        double total = targetBytes * 8.0 * margin / durationSeconds;
        if (!hasAudio) return new Bitrates((int) Math.max(MIN_VIDEO_BITRATE, Math.round(total)), 0);
        for (int audio : AUDIO_BITRATE_CANDIDATES) {
            double video = total - audio;
            if (video >= MIN_VIDEO_BITRATE) return new Bitrates((int) Math.round(video), audio);
        }
        return new Bitrates(MIN_VIDEO_BITRATE, AUDIO_BITRATE_CANDIDATES[AUDIO_BITRATE_CANDIDATES.length - 1]);
    }

    /** As refineVideoBitrate in bitrate.ts: scales by how far the last pass landed off. */
    static int refineVideoBitrate(int previousVideo, int audio, long actualBytes,
            double durationSeconds, long targetBytes, double margin) {
        double target = targetBytes * margin;
        double audioBytes = audio * durationSeconds / 8;
        double actualVideo = Math.max(1, actualBytes - audioBytes);
        double targetVideo = Math.max(1, target - audioBytes);
        double ratio = Math.min(5, Math.max(0.15, targetVideo / actualVideo));
        return (int) Math.max(MIN_VIDEO_BITRATE, Math.round(previousVideo * ratio));
    }

    /** Output picture: the short side to scale to (0 keeps the source) and frame rate (0 keeps it). */
    static final class Geometry {
        final int shortSide;
        final double frameRate;

        Geometry(int shortSide, double frameRate) {
            this.shortSide = shortSide;
            this.frameRate = frameRate;
        }
    }

    private static double bitsPerPixel(int bitrate, double w, double h, double fps) {
        return bitrate / (w * h * fps);
    }

    /**
     * As planOutputGeometry in bitrate.ts: frame rate goes first, then the
     * picture steps down until each pixel gets enough bits. Never upscales.
     * {@code sourceFps} is 0 when unknown.
     */
    static Geometry planGeometry(int width, int height, double sourceFps, int videoBitrate, boolean hevc) {
        double minBpp = hevc ? 0.03 : 0.045;
        double fps = sourceFps;
        if (fps > MAX_FRAME_RATE) fps /= Math.ceil(fps / MAX_FRAME_RATE);
        double budgeted = fps > 0 ? fps : 30;
        if (fps >= MIN_FRAME_RATE_TO_HALVE && bitsPerPixel(videoBitrate, width, height, budgeted) < minBpp) {
            fps /= 2;
            budgeted = fps;
        }
        int shortSide = Math.min(width, height);
        int scaleTo = 0;
        if (bitsPerPixel(videoBitrate, width, height, budgeted) < minBpp) {
            int last = 0;
            for (int rung : SHORT_SIDE_LADDER) {
                if (rung >= shortSide) continue;
                last = rung;
                double s = (double) rung / shortSide;
                if (bitsPerPixel(videoBitrate, width * s, height * s, budgeted) >= minBpp) {
                    scaleTo = rung;
                    break;
                }
            }
            if (scaleTo == 0) scaleTo = last;
        }
        double outFps = fps != sourceFps ? fps : 0;
        return new Geometry(scaleTo, outFps);
    }

    /** As stepDownGeometry in bitrate.ts; null when there is nothing left to give up. */
    static Geometry stepDown(Geometry current, int width, int height, double sourceFps) {
        int shortSide = current.shortSide > 0 ? current.shortSide : Math.min(width, height);
        for (int rung : SHORT_SIDE_LADDER) {
            if (rung < shortSide) return new Geometry(rung, current.frameRate);
        }
        if (LAST_RESORT_SHORT_SIDE < shortSide) return new Geometry(LAST_RESORT_SHORT_SIDE, current.frameRate);
        double fps = current.frameRate > 0 ? current.frameRate : sourceFps;
        if (fps > 0 && fps / 2 >= MIN_LAST_RESORT_FRAME_RATE) return new Geometry(shortSide, fps / 2);
        return null;
    }
}
