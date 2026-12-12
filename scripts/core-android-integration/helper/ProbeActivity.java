package org.mihomet.coreintegration.probe;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Process;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Finite requests to a synthetic TEST-NET address only, from a UID included by the real VPN. */
public final class ProbeActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView text = new TextView(this);
        text.setText("Controlled core TCP/UDP probe");
        setContentView(text);
        final String request = getIntent().getStringExtra("requestId");
        final String protocol = getIntent().getStringExtra("protocol");
        new Thread(() -> {
            int status = -1;
            String body = "";
            String error = "";
            HttpURLConnection connection = null;
            try {
                if (request == null || !request.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid synthetic request id");
                if ("udp".equals(protocol)) {
                    byte[] payload = ("core-udp-" + request).getBytes(StandardCharsets.UTF_8);
                    try (DatagramSocket socket = new DatagramSocket()) {
                        socket.setSoTimeout(4000);
                        socket.connect(InetAddress.getByAddress(new byte[]{(byte)203, 0, 113, 42}), 19808);
                        socket.send(new DatagramPacket(payload, payload.length));
                        DatagramPacket response = new DatagramPacket(new byte[512], 512);
                        socket.receive(response);
                        body = new String(response.getData(), response.getOffset(), response.getLength(), StandardCharsets.UTF_8);
                        status = 200;
                    }
                } else if ("tcp".equals(protocol)) {
                    connection = (HttpURLConnection) new URL("http://203.0.113.42:19808/" + request).openConnection();
                    connection.setConnectTimeout(4000);
                    connection.setReadTimeout(4000);
                    connection.setInstanceFollowRedirects(false);
                    status = connection.getResponseCode();
                    try (InputStream input = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                        byte[] chunk = new byte[128];
                        int count;
                        while (bytes.size() < 512 && (count = input.read(chunk, 0, Math.min(chunk.length, 512 - bytes.size()))) != -1) bytes.write(chunk, 0, count);
                        body = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                    }
                } else throw new IllegalArgumentException("Unknown synthetic protocol");
            } catch (Exception failure) { error = failure.getClass().getSimpleName(); }
            finally { if (connection != null) connection.disconnect(); }
            final Intent result = new Intent("org.mihomet.coreintegration.RESULT").setPackage("org.mihomet.app")
                .putExtra("requestId", request).putExtra("protocol", protocol).putExtra("uid", Process.myUid())
                .putExtra("status", status).putExtra("body", body).putExtra("error", error);
            runOnUiThread(() -> { finish(); sendBroadcast(result); });
        }, "bounded-core-integration-probe").start();
    }
}
