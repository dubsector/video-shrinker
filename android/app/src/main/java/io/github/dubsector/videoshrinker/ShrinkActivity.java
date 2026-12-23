package io.github.dubsector.videoshrinker;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The small "Shrink in the background" screen: pick a target size, press
 * Shrink, and ShrinkService does the rest with the app closed.
 *
 * Reached two ways: as its own entry in the share sheet ("Shrink in
 * background", next to the usual one that opens the web app), and from the
 * web app's "Shrink in the background" link inside the Android app, which
 * opens videoshrinker://pick and lets the user choose a video here.
 *
 * Built in code and styled like ShareRelayActivity's dialog, for the same
 * reason: the translucent theme would draw framework dialogs in the old
 * pre-Material style.
 */
public class ShrinkActivity extends Activity {

    private static final int[] PRESETS_MB = {10, 20, 50, 100};
    private static final int DEFAULT_MB = 20;
    private static final int PICK_REQUEST = 1;
    private static final int NOTIFY_REQUEST = 2;
    private static final String PREFS = "shrink";
    private static final String PREF_TARGET = "targetMb";

    private Uri source;
    private String name;
    private int targetMb;
    private Dialog dialog;
    private final List<TextView> presetViews = new ArrayList<>();

    private int accent = 0xFF5865F2;
    private int titleColor;
    private int textColor;
    private int surface;
    private int chipColor;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (ShrinkService.running) {
            Toast.makeText(this, R.string.shrinkAlreadyRunning, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        targetMb = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(PREF_TARGET, DEFAULT_MB);
        source = sharedUri(getIntent());
        if (source != null) {
            showDialog();
        } else if (savedInstanceState == null) {
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT)
                    .setType("video/*")
                    .addCategory(Intent.CATEGORY_OPENABLE);
            try {
                startActivityForResult(pick, PICK_REQUEST);
            } catch (Exception e) {
                finish();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_REQUEST) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            finish();
            return;
        }
        source = data.getData();
        showDialog();
    }

    /** The shared video, from EXTRA_STREAM or the ClipData, as ShareRelayActivity finds it. */
    private Uri sharedUri(Intent intent) {
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return null;
        Uri uri = null;
        try {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        } catch (RuntimeException ignored) {
            // A sender put something other than a Uri under EXTRA_STREAM.
        }
        ClipData clip = intent.getClipData();
        if (uri == null && clip != null && clip.getItemCount() > 0) uri = clip.getItemAt(0).getUri();
        return uri;
    }

    private void showDialog() {
        long size = -1;
        name = null;
        try (Cursor cursor = getContentResolver().query(source,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                name = cursor.getString(0);
                if (!cursor.isNull(1)) size = cursor.getLong(1);
            }
        } catch (Exception ignored) {
            // Name and size are only for show.
        }
        if (name == null || name.isEmpty()) name = "video";
        name = name.replaceAll("[/\\\\]", "_");

        boolean night = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        surface = night ? 0xFF23242D : 0xFFFFFFFF;
        titleColor = night ? 0xFFF3F4F6 : 0xFF08060D;
        textColor = night ? 0xFF9CA3AF : 0xFF6B6375;
        chipColor = night ? 0xFF33343F : 0xFFF0F1FA;

        dialog = new Dialog(this, night
                ? android.R.style.Theme_Material_Dialog_NoActionBar
                : android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        LinearLayout layout = new LinearLayout(dialog.getContext());
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(24), dp(24), dp(14));

        TextView title = text(R.string.shrinkScreenTitle, 20, titleColor);
        layout.addView(title);

        TextView file = new TextView(dialog.getContext());
        file.setText(size > 0 ? name + " · " + ShrinkService.formatMb(size) : name);
        file.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        file.setTextColor(textColor);
        file.setSingleLine(true);
        file.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        layout.addView(file, margins(dp(8), 0));

        layout.addView(text(R.string.shrinkTargetLabel, 14, titleColor), margins(dp(20), 0));
        LinearLayout presets = new LinearLayout(dialog.getContext());
        presets.setOrientation(LinearLayout.HORIZONTAL);
        for (final int mb : PRESETS_MB) {
            TextView chip = new TextView(dialog.getContext());
            chip.setText(String.format(Locale.getDefault(), "%d MB", mb));
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(0, dp(10), 0, dp(10));
            chip.setTag(mb);
            chip.setOnClickListener(v -> {
                targetMb = mb;
                paintPresets();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (!presetViews.isEmpty()) params.leftMargin = dp(8);
            presets.addView(chip, params);
            presetViews.add(chip);
        }
        boolean known = false;
        for (int mb : PRESETS_MB) known |= mb == targetMb;
        if (!known) targetMb = DEFAULT_MB;
        paintPresets();
        layout.addView(presets, margins(dp(10), 0));

        layout.addView(text(R.string.shrinkExplain, 13, textColor), margins(dp(16), 0));

        LinearLayout buttons = new LinearLayout(dialog.getContext());
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        if (Intent.ACTION_SEND.equals(getIntent().getAction())) {
            TextView full = button(R.string.shrinkOpenFullApp);
            full.setOnClickListener(v -> openFullApp());
            buttons.addView(full);
            View spacer = new View(dialog.getContext());
            buttons.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        }
        TextView cancel = button(android.R.string.cancel);
        cancel.setOnClickListener(v -> finish());
        buttons.addView(cancel);
        TextView shrink = button(R.string.shrinkStart);
        shrink.setOnClickListener(v -> askThenStart());
        buttons.addView(shrink);
        LinearLayout.LayoutParams buttonParams = margins(dp(14), 0);
        buttonParams.rightMargin = -dp(14);
        layout.addView(buttons, buttonParams);

        GradientDrawable background = new GradientDrawable();
        background.setColor(surface);
        background.setCornerRadius(dp(28));
        dialog.setContentView(layout);
        dialog.setOnCancelListener(d -> finish());
        dialog.getWindow().setBackgroundDrawable(background);
        int width = Math.min(dp(360), getResources().getDisplayMetrics().widthPixels - dp(48));
        dialog.getWindow().setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        dialog.show();
    }

    private void paintPresets() {
        for (TextView chip : presetViews) {
            boolean active = (Integer) chip.getTag() == targetMb;
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadius(dp(12));
            shape.setColor(active ? accent : chipColor);
            chip.setBackground(shape);
            chip.setTextColor(active ? 0xFFFFFFFF : titleColor);
        }
    }

    /** Android 13+ needs the notification permission for the progress and done alerts. */
    private void askThenStart() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY_REQUEST);
            return;
        }
        start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        // Shrinks either way; without the permission it just can't say when it's done.
        if (requestCode == NOTIFY_REQUEST) start();
    }

    private void start() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(PREF_TARGET, targetMb).apply();
        Intent intent = new Intent(this, ShrinkService.class)
                .setData(source)
                .putExtra(ShrinkService.EXTRA_TARGET_MB, targetMb)
                .putExtra(ShrinkService.EXTRA_NAME, name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
        Toast.makeText(this, R.string.shrinkStarted, Toast.LENGTH_LONG).show();
        finish();
    }

    /** Hands the share to the usual path, which opens it in the web app. */
    private void openFullApp() {
        Intent forward = new Intent(getIntent());
        forward.setClass(this, ShareRelayActivity.class);
        forward.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(forward);
        finish();
    }

    private TextView text(int res, int sp, int color) {
        TextView view = new TextView(dialog.getContext());
        view.setText(res);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        return view;
    }

    private TextView button(int res) {
        TextView view = new TextView(dialog.getContext());
        view.setText(res);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        view.setTextColor(accent);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setPadding(dp(14), dp(10), dp(14), dp(10));
        TypedValue ripple = new TypedValue();
        if (dialog.getContext().getTheme().resolveAttribute(
                android.R.attr.selectableItemBackgroundBorderless, ripple, true)) {
            view.setBackgroundResource(ripple.resourceId);
        }
        return view;
    }

    private LinearLayout.LayoutParams margins(int top, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = top;
        params.bottomMargin = bottom;
        return params;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onDestroy() {
        if (dialog != null) dialog.dismiss();
        super.onDestroy();
    }
}
