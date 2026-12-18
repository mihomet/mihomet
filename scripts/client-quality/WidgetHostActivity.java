package org.mihomet.clientquality.probe;

import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Bundle;
import android.os.Process;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;

/** Separate-UID, actually bound widget host, installed only on fresh task-owned AVDs. */
public final class WidgetHostActivity extends Activity {
    private static final int HOST_ID = 120126;
    private static final String PROVIDER_PACKAGE = "org.mihomet.app";
    private AppWidgetHost host;
    private AppWidgetHostView widget;
    private int widgetId;
    private String configurationKey;
    private int previousWidth = -1;
    private int previousHeight = -1;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        configure();
    }

    private void configure() {
        Intent command = getIntent();
        Configuration config = new Configuration(getResources().getConfiguration());
        config.fontScale = command.getFloatExtra("fontScale", 1f);
        config.setLocale(Locale.forLanguageTag(command.getStringExtra("language") == null ? "en" : command.getStringExtra("language")));
        config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) |
            (command.getBooleanExtra("night", false) ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        configurationKey = key(command);
        setRequestedOrientation(command.getBooleanExtra("landscape", false) ?
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        Context configured = createConfigurationContext(config);
        host = new AppWidgetHost(configured, HOST_ID);
        widgetId = getPreferences(MODE_PRIVATE).getInt("widgetId", 0);
        AppWidgetManager manager = AppWidgetManager.getInstance(configured);
        ComponentName provider = new ComponentName(PROVIDER_PACKAGE, "org.mihomet.app.service.MihometWidgetProvider");
        if (widgetId == 0 || manager.getAppWidgetInfo(widgetId) == null) {
            widgetId = host.allocateAppWidgetId();
            getPreferences(MODE_PRIVATE).edit().putInt("widgetId", widgetId).apply();
            if (!manager.bindAppWidgetIdIfAllowed(widgetId, provider)) {
                throw new IllegalStateException("Owned host bind permission was not granted");
            }
        }
        AppWidgetProviderInfo info = manager.getAppWidgetInfo(widgetId);
        if (info == null) throw new IllegalStateException("Bound provider is missing");
        widget = host.createView(configured, widgetId, info);
        FrameLayout frame = new FrameLayout(configured);
        frame.setBackgroundColor(command.getBooleanExtra("night", false) ? 0xff151515 : 0xffeeeeee);
        frame.addView(widget, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        setContentView(frame);
        applyCommand();
    }

    @Override protected void onStart() { super.onStart(); if (host != null) host.startListening(); }
    @Override protected void onStop() { if (host != null) host.stopListening(); super.onStop(); }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!key(intent).equals(configurationKey)) { recreate(); return; }
        applyCommand();
    }

    private static String key(Intent intent) {
        return intent.getFloatExtra("fontScale", 1f) + ":" + intent.getStringExtra("language") + ":" +
            intent.getBooleanExtra("night", false) + ":" + intent.getBooleanExtra("landscape", false);
    }

    private void applyCommand() {
        Intent command = getIntent();
        if (command.getBooleanExtra("delete", false)) {
            host.deleteAppWidgetId(widgetId);
            getPreferences(MODE_PRIVATE).edit().remove("widgetId").apply();
            finish();
            return;
        }
        int width = command.getIntExtra("width", 180);
        int height = command.getIntExtra("height", 132);
        float density = getResources().getDisplayMetrics().density;
        android.graphics.Rect padding = AppWidgetHostView.getDefaultPaddingForWidget(this,
            new ComponentName(PROVIDER_PACKAGE, "org.mihomet.app.service.MihometWidgetProvider"), null);
        int horizontalPadding = Math.round((padding.left + padding.right) / density);
        int verticalPadding = Math.round((padding.top + padding.bottom) / density);
        FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) widget.getLayoutParams();
        layout.width = (int) Math.ceil(width * density) + padding.left + padding.right;
        layout.height = (int) Math.ceil(height * density) + padding.top + padding.bottom;
        widget.setLayoutParams(layout);
        if (width != previousWidth || height != previousHeight) {
            widget.updateAppWidgetSize(null, width + horizontalPadding, height + verticalPadding,
                width + horizontalPadding, height + verticalPadding);
            previousWidth = width;
            previousHeight = height;
        }
        widget.postDelayed(() -> {
            if (command.getBooleanExtra("tap", false)) {
                View root = widget.findViewById(id("widget_root"));
                if (root != null) root.performClick();
            }
            report(command.getStringExtra("requestId"));
        }, 350);
    }

    private int id(String name) {
        try { return getPackageManager().getResourcesForApplication(PROVIDER_PACKAGE).getIdentifier(name, "id", PROVIDER_PACKAGE); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private int surfaceColor(android.graphics.drawable.Drawable drawable) {
        if (drawable instanceof android.graphics.drawable.LayerDrawable) {
            drawable = ((android.graphics.drawable.LayerDrawable) drawable).getDrawable(0);
        }
        if (drawable instanceof android.graphics.drawable.GradientDrawable) {
            android.content.res.ColorStateList color = ((android.graphics.drawable.GradientDrawable) drawable).getColor();
            if (color != null) return color.getDefaultColor();
        }
        throw new IllegalStateException("Expected the real widget shape background");
    }

    private void report(String request) {
        Intent result = new Intent("org.mihomet.widgetquality.HOST_RESULT").setPackage(PROVIDER_PACKAGE);
        result.putExtra("requestId", request).putExtra("uid", Process.myUid()).putExtra("widgetId", widgetId)
            .putExtra("bound", AppWidgetManager.getInstance(this).getAppWidgetInfo(widgetId) != null)
            .putExtra("width", widget.getWidth()).putExtra("height", widget.getHeight())
            .putExtra("orientation", getResources().getConfiguration().orientation)
            .putExtra("fontScale", widget.getContext().getResources().getConfiguration().fontScale);
        View root = widget.findViewById(id("widget_root"));
        result.putExtra("rendered", root != null);
        if (root != null) {
            result.putExtra("description", String.valueOf(root.getContentDescription()));
            result.putExtra("surfaceColor", surfaceColor(root.getBackground()));
            View progress = root.findViewById(id("widget_progress"));
            result.putExtra("progress", progress != null && progress.isShown());
            if (progress instanceof android.widget.ProgressBar) {
                android.content.res.ColorStateList tint = ((android.widget.ProgressBar) progress).getIndeterminateTintList();
                if (tint != null) result.putExtra("progressColor", tint.getDefaultColor());
            }
            int[] location = new int[2];
            root.getLocationOnScreen(location);
            result.putExtra("left", location[0]).putExtra("top", location[1]);
            if (progress != null) {
                progress.getLocationOnScreen(location);
                result.putExtra("progressLeft", location[0]).putExtra("progressTop", location[1])
                    .putExtra("progressWidth", progress.getWidth()).putExtra("progressHeight", progress.getHeight());
            }
            TextView status = root.findViewById(id("widget_status"));
            if (status != null) {
                result.putExtra("status", status.getText().toString()).putExtra("statusColor", status.getCurrentTextColor())
                    .putExtra("textWidth", status.getWidth() - status.getPaddingLeft() - status.getPaddingRight())
                    .putExtra("textHeight", status.getHeight() - status.getPaddingTop() - status.getPaddingBottom());
                if (status.getLayout() != null) result.putExtra("lineWidth", status.getLayout().getLineWidth(0))
                    .putExtra("lineHeight", status.getLayout().getHeight()).putExtra("ellipsis", status.getLayout().getEllipsisCount(0));
            }
            View control = root.findViewById(id("widget_control"));
            if (control != null) {
                result.putExtra("controlWidth", control.getWidth());
                if (control.getBackground() != null) result.putExtra("controlColor", surfaceColor(control.getBackground()));
            }
            TextView mode = root.findViewById(id("widget_mode"));
            if (mode != null) {
                result.putExtra("modeColor", mode.getCurrentTextColor());
                if (mode.getBackground() != null) result.putExtra("modeSurfaceColor", surfaceColor(mode.getBackground()));
            }
            View indicator = root.findViewById(id("widget_indicator"));
            if (indicator != null) result.putExtra("indicatorColor", surfaceColor(indicator.getBackground()));
            if (request != null && request.matches("[a-zA-Z0-9_-]{1,100}")) {
                File file = new File(getExternalFilesDir(null), request + "-" + java.util.UUID.randomUUID() + ".png");
                try (FileOutputStream stream = new FileOutputStream(file)) {
                    Bitmap image = Bitmap.createBitmap(widget.getWidth(), widget.getHeight(), Bitmap.Config.ARGB_8888);
                    widget.draw(new Canvas(image));
                    int sampleY = Math.min(image.getHeight() - 1, Math.max(0, root.getTop() + 12));
                    result.putExtra("backgroundColor", image.getPixel(image.getWidth() / 2, sampleY));
                    image.compress(Bitmap.CompressFormat.PNG, 100, stream);
                    image.recycle();
                    result.putExtra("image", file.getName());
                    byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(file.toPath()));
                    StringBuilder hex = new StringBuilder();
                    for (byte value : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
                    result.putExtra("imageSha256", hex.toString());
                } catch (Exception failure) { result.putExtra("error", failure.toString()); }
            }
        }
        if (request != null && request.matches("[a-zA-Z0-9_-]{1,100}")) {
            try (FileOutputStream stream = new FileOutputStream(new File(getExternalFilesDir(null), request + ".json"))) {
                org.json.JSONObject receipt = new org.json.JSONObject();
                Bundle extras = result.getExtras();
                if (extras != null) for (String field : extras.keySet()) receipt.put(field, extras.get(field));
                stream.write(receipt.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception failure) { result.putExtra("error", failure.toString()); }
        }
        sendBroadcast(result);
    }
}
