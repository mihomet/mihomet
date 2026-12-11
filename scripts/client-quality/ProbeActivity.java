package org.mihomet.clientquality.probe;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Process;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Task-owned emulator helper. Its UID must differ from the VPN app excluded by TunBuilder. */
public final class ProbeActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView text = new TextView(this);
        text.setText("Mihomet controlled endpoint probe");
        setContentView(text);
        final String address = getIntent().getStringExtra("url");
        final String request = getIntent().getStringExtra("requestId");
        new Thread(() -> {
            int status = -1;
            String body = "";
            String error = "";
            HttpURLConnection connection = null;
            try {
                URL endpoint = new URL(address);
                if (!"http".equals(endpoint.getProtocol()) || !"203.0.113.42".equals(endpoint.getHost()) || endpoint.getPort() != 19808) {
                    throw new IllegalArgumentException("Only the synthetic controlled destination is allowed");
                }
                connection = (HttpURLConnection) endpoint.openConnection();
                connection.setConnectTimeout(6000);
                connection.setReadTimeout(6000);
                connection.setInstanceFollowRedirects(false);
                status = connection.getResponseCode();
                try (InputStream input = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                    byte[] chunk = new byte[128];
                    int read;
                    while (bytes.size() < 512 && (read = input.read(chunk, 0, Math.min(chunk.length, 512 - bytes.size()))) != -1) {
                        bytes.write(chunk, 0, read);
                    }
                    body = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (Exception failure) {
                error = failure.getClass().getSimpleName();
            } finally {
                if (connection != null) connection.disconnect();
            }
            Intent result = new Intent("org.mihomet.clientquality.RESULT").setPackage("org.mihomet.app");
            result.putExtra("requestId", request).putExtra("uid", Process.myUid()).putExtra("status", status)
                .putExtra("body", body).putExtra("error", error);
            sendBroadcast(result);
            runOnUiThread(this::finish);
        }, "bounded-client-quality-probe").start();
    }
}
