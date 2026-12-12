package org.mihomet.coreintegration.probe;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/** Windowless, bounded synthetic requests from the real helper UID; one worker at a time. */
public final class ProofReceiver extends BroadcastReceiver {
    private static final class WrongFrameException extends Exception {}
    private static final AtomicBoolean busy = new AtomicBoolean();
    @Override public void onReceive(Context context, Intent intent) {
        final PendingResult pending = goAsync();
        if (!busy.compareAndSet(false, true)) { pending.finish(); return; }
        new Thread(() -> {
            String request = intent.getStringExtra("requestId");
            String protocol = intent.getStringExtra("protocol");
            String body = "";
            String error = "";
            int status = -1;
            int replies = 0;
            boolean socketCreated = false;
            boolean attempted = false;
            String failureKind = "";
            try {
                if (request == null || !request.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid nonce");
                String target = intent.getStringExtra("proofTarget");
                if (!"host".equals(target) && !"testnet".equals(target)) throw new IllegalArgumentException("Invalid proof target");
                String host = "host".equals(target) ? "10.0.2.2" : "203.0.113.42";
                int port = "host".equals(target) ? intent.getIntExtra("proofPort", -1) : 19808;
                if (port < 1024 || port > 65535) throw new IllegalArgumentException("Invalid proof port");
                if (!"tcp".equals(protocol) && !"udp".equals(protocol)) throw new IllegalArgumentException("Invalid protocol");
                int repeats = intent.getIntExtra("proofRepeat", 1);
                if (repeats < 1 || repeats > 24 || ("udp".equals(protocol) && repeats != 1)) throw new IllegalArgumentException("Invalid repeat count");
                byte[] payload = (request + "\n").getBytes(StandardCharsets.US_ASCII);
                if ("udp".equals(protocol)) {
                    try (DatagramSocket socket = new DatagramSocket()) {
                        socketCreated = true;
                        socket.setSoTimeout(2500);
                        attempted = true;
                        socket.connect(InetAddress.getByName(host), port);
                        socket.send(new DatagramPacket(payload, payload.length));
                        DatagramPacket response = new DatagramPacket(new byte[128], 128);
                        socket.receive(response);
                        body = new String(response.getData(), response.getOffset(), response.getLength(), StandardCharsets.US_ASCII);
                        if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
                    }
                } else if ("tcp".equals(protocol)) {
                    try (Socket socket = new Socket()) {
                        socketCreated = true; attempted = true;
                        socket.connect(new InetSocketAddress(host, port), 2500); socket.setSoTimeout(2500);
                        for (int tick = 0; tick < repeats; tick++) {
                            socket.getOutputStream().write(payload);
                            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                            while (true) {
                                int ch = socket.getInputStream().read();
                                if (ch == -1) {
                                    if (bytes.size() != 0) throw new WrongFrameException();
                                    throw new EOFException("Peer closed before frame");
                                }
                                if (ch == 10) break;
                                if (bytes.size() >= 128) throw new WrongFrameException();
                                bytes.write(ch);
                            }
                            body = new String(bytes.toByteArray(), StandardCharsets.US_ASCII);
                            if (!("vpn-proof:" + request).equals(body)) throw new WrongFrameException();
                            replies++;
                            if (tick + 1 < repeats) Thread.sleep(500);
                        }
                    }
                } else throw new IllegalArgumentException("Invalid protocol");
                if (!("vpn-proof:" + request).equals(body)) throw new WrongFrameException();
                if ("udp".equals(protocol)) replies = 1;
                status = 200;
            } catch (WrongFrameException failure) { error = "WrongFrame"; failureKind = "invalid_frame"; }
            catch (IllegalArgumentException failure) { error = "InvalidInput"; failureKind = "invalid_input"; }
            catch (EOFException failure) { error = "EOFException"; failureKind = "network_eof"; }
            catch (IOException failure) { error = failure.getClass().getSimpleName(); failureKind = "network_io"; }
            catch (Exception failure) { error = failure.getClass().getSimpleName(); failureKind = "internal"; }
            finally {
                if (status != 200) body = "";
                busy.set(false);
                try {
                    context.sendBroadcast(new Intent("org.mihomet.coreintegration.RESULT").setPackage("org.mihomet.app")
                        .putExtra("requestId", request).putExtra("protocol", protocol).putExtra("uid", Process.myUid())
                        .putExtra("socketCreated", socketCreated).putExtra("attempted", attempted).putExtra("failureKind", failureKind)
                        .putExtra("proofReplies", replies).putExtra("status", status).putExtra("body", body).putExtra("error", error));
                } finally { pending.finish(); }
            }
        }, "bounded-vpn-proof").start();
    }
}
