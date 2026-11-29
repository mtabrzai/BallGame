package com.neonbounce.tv;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * UDP discovery of Neon Bounce TVs on the local Wi-Fi (same model as FireCric):
 * broadcasts NEONBOUNCE_DISCOVER 1 to UDP 8772 (255.255.255.255 + subnet broadcast)
 * and collects `NEONBOUNCE 1 &lt;ip&gt; &lt;port&gt; &lt;name&gt;` replies. The room code is
 * never broadcast — it is only exchanged over the WebSocket session afterwards.
 *
 * Pure Java so it can be tested on the JVM. Call probe() from a background thread.
 */
public final class Discovery {

    public static class TvInfo {
        public final String ip;
        public final int port;
        public final String name;

        public TvInfo(String ip, int port, String name) {
            this.ip = ip;
            this.port = port;
            this.name = name;
        }

        @Override
        public String toString() {
            return name + "  (" + ip + ":" + port + ")";
        }
    }

    private Discovery() {
    }

    /** One discovery sweep; blocking; returns found TVs (possibly empty), de-duplicated by IP. */
    public static List<TvInfo> probe(int timeoutMs) throws IOException {
        List<TvInfo> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        DatagramSocket sock = new DatagramSocket();
        try {
            sock.setBroadcast(true);
            sock.setSoTimeout(400);
            byte[] req = MiniServer.DISCOVER_REQUEST.getBytes(StandardCharsets.UTF_8);
            List<InetAddress> targets = new ArrayList<>();
            targets.add(InetAddress.getByName("255.255.255.255"));
            String ip = MiniServer.localIpv4();
            if (ip != null) {
                int dot = ip.lastIndexOf('.');
                if (dot > 0) {
                    targets.add(InetAddress.getByName(ip.substring(0, dot + 1) + "255"));
                }
            }
            for (InetAddress t : targets) {
                try {
                    sock.send(new DatagramPacket(req, req.length, t, MiniServer.DISCOVERY_UDP_PORT));
                } catch (IOException ignored) { }
            }
            byte[] buf = new byte[256];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (SocketTimeoutException e) {
                    if (System.currentTimeMillis() >= deadline) break;
                    continue;
                }
                String line = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                if (!line.startsWith(MiniServer.DISCOVER_REPLY_PREFIX)) continue;
                String[] f = line.split("\\s+");
                if (f.length < 4) continue;
                try {
                    String tip = f[2];
                    int tport = Integer.parseInt(f[3]);
                    StringBuilder name = new StringBuilder();
                    for (int i = 4; i < f.length; i++) {
                        if (name.length() > 0) name.append(' ');
                        name.append(f[i]);
                    }
                    if (seen.add(tip)) {
                        found.add(new TvInfo(tip, tport, name.toString()));
                    }
                } catch (NumberFormatException ignored) { }
            }
        } finally {
            sock.close();
        }
        return found;
    }
}
