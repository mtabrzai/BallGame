package com.neonbounce.tv;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Self-contained game server inside the Fire TV app (port of server.js + lib/wsmini.js).
 *
 * - HTTP: serves the bundled web app (assets/web) so the TV WebView loads http://127.0.0.1:&lt;port&gt;/
 * - WebSocket: same protocol as server.js ({t:hello|i|a} in, {t:welcome|err|s|e} out), /ws or any path
 * - 60 fps server-authoritative simulation with 4-letter rooms
 * - UDP discovery responder (like FireCric): answers NEONBOUNCE_DISCOVER 1 with NEONBOUNCE 1 &lt;ip&gt; &lt;port&gt; &lt;name&gt;
 *
 * Pure Java (no android.* imports) so it can be unit-tested on the JVM via main().
 */
public class MiniServer {

    public interface AssetSource {
        /** @param path URL path starting with '/', e.g. "/index.html" */
        byte[] read(String path) throws IOException;
    }

    public static final int DEFAULT_HTTP_PORT = 8080;
    public static final int DISCOVERY_UDP_PORT = 8772;
    public static final String DISCOVER_REQUEST = "NEONBOUNCE_DISCOVER 1";
    public static final String DISCOVER_REPLY_PREFIX = "NEONBOUNCE 1 ";

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private static final int W = 1920;
    private static final int H = 1080;
    private static final int PADDLE_H = 28;
    private static final int PADDLE_Y = H - 100;
    private static final int PWT = 28; // paddle thickness in 2-player (side) mode
    private static final int BALL_R = 16;
    private static final long TICK_MS = 1000 / 60;
    private static final long ROOM_TTL_MS = 5 * 60 * 1000;
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    // Difficulty levels: level 1 = big paddle + slow ball; higher levels shrink
    // the paddle and speed the ball up. Level up every LEVEL_UP_EVERY hits.
    private static final int[][] LEVELS = {
        {525, 540}, {420, 640}, {336, 740}, {273, 850}, {210, 980},
    };
    private static final int LEVEL_UP_EVERY = 5;

    private static final Map<String, String> MIME = new LinkedHashMap<>();
    static {
        MIME.put(".html", "text/html; charset=utf-8");
        MIME.put(".js", "text/javascript; charset=utf-8");
        MIME.put(".css", "text/css; charset=utf-8");
        MIME.put(".json", "application/json; charset=utf-8");
        MIME.put(".webmanifest", "application/manifest+json; charset=utf-8");
        MIME.put(".png", "image/png");
        MIME.put(".svg", "image/svg+xml");
        MIME.put(".ico", "image/x-icon");
    }

    private final AssetSource assets;
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final List<WSConn> conns = new CopyOnWriteArrayList<>();
    private ServerSocket serverSocket;
    private DatagramSocket udpSocket;
    private ScheduledExecutorService ticker;
    private volatile boolean running;
    private int httpPort = -1;

    public MiniServer(AssetSource assets) {
        this.assets = assets;
    }

    public int getPort() {
        return httpPort;
    }

    public synchronized int start(int preferredPort) throws IOException {
        if (running) {
            return httpPort;
        }
        serverSocket = new ServerSocket(preferredPort);
        httpPort = serverSocket.getLocalPort();
        running = true;
        startDiscovery();
        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "nb-tick");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(this::tickAll, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
        Thread accept = new Thread(this::acceptLoop, "nb-accept");
        accept.setDaemon(true);
        accept.start();
        return httpPort;
    }

    public synchronized void stop() {
        running = false;
        if (ticker != null) {
            ticker.shutdownNow();
        }
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) { }
        }
        if (udpSocket != null) {
            udpSocket.close();
        }
        for (WSConn c : conns) {
            c.close();
        }
    }

    // ---------------- HTTP + accept loop ----------------

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                s.setTcpNoDelay(true);
                Thread t = new Thread(() -> handleConnection(s), "nb-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) {
                    // transient; keep accepting
                }
            }
        }
    }

    private void handleConnection(Socket s) {
        try {
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            String header = readHttpHeader(in);
            if (header == null) {
                s.close();
                return;
            }
            String[] lines = header.split("\r\n");
            String requestLine = lines[0];
            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
                            lines[i].substring(c + 1).trim());
                }
            }
            String path = requestLine.split(" ")[1];
            String upgrade = headers.get("upgrade");
            if (upgrade != null && upgrade.equalsIgnoreCase("websocket") && headers.containsKey("sec-websocket-key")) {
                handshake(s, in, headers.get("sec-websocket-key"));
                WSConn conn = new WSConn(s, in);
                conns.add(conn);
                conn.readLoop();
                conns.remove(conn);
            } else {
                serveHttp(s, path);
            }
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private static String readHttpHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while ((b = in.read()) != -1) {
            buf.write(b);
            matched = (b == (end[matched] & 0xff)) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == 4) {
                return buf.toString("UTF-8");
            }
            if (buf.size() > 16384) {
                return null;
            }
        }
        return null;
    }

    private void serveHttp(Socket s, String rawPath) throws IOException {
        OutputStream out = s.getOutputStream();
        String p;
        try {
            p = java.net.URLDecoder.decode(rawPath, "UTF-8");
        } catch (IllegalArgumentException e) {
            p = rawPath;
        }
        if (p.equals("/healthz")) {
            writeHttp(out, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
            s.close();
            return;
        }
        if (p.equals("/")) {
            p = "/index.html";
        } else if (!p.contains(".")) {
            p = p + ".html";
        }
        if (p.contains("..")) {
            writeHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
            s.close();
            return;
        }
        byte[] data;
        try {
            data = assets.read(p);
        } catch (IOException e) {
            data = null;
        }
        if (data == null) {
            writeHttp(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
        } else {
            String ext = p.substring(p.lastIndexOf('.')).toLowerCase(Locale.US);
            String mime = MIME.getOrDefault(ext, "application/octet-stream");
            writeHttp(out, 200, mime, data);
        }
        s.close();
    }

    private static void writeHttp(OutputStream out, int code, String mime, byte[] data) throws IOException {
        String reason = code == 200 ? "OK" : code == 404 ? "Not Found" : "Forbidden";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    // ---------------- WebSocket ----------------

    private void handshake(Socket s, BufferedInputStream in, String key) throws IOException {
        String accept = b64(sha1((key + WS_GUID).getBytes(StandardCharsets.UTF_8)));
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        s.getOutputStream().write(resp.getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    private class WSConn {
        final Socket socket;
        final BufferedInputStream in;
        volatile boolean closed;
        volatile Room room;
        volatile int you; // 2-player slot: 1 = left, 2 = right, 0 = spectator

        WSConn(Socket socket, BufferedInputStream in) {
            this.socket = socket;
            this.in = in;
        }

        void readLoop() {
            List<byte[]> frags = new ArrayList<>();
            try {
                while (!closed) {
                    int b0 = in.read();
                    if (b0 < 0) break;
                    int b1 = in.read();
                    if (b1 < 0) break;
                    boolean fin = (b0 & 0x80) != 0;
                    int op = b0 & 0x0f;
                    boolean masked = (b1 & 0x80) != 0;
                    int len = b1 & 0x7f;
                    if (len == 126) {
                        len = ((in.read() & 0xff) << 8) | (in.read() & 0xff);
                    } else if (len == 127) {
                        long l = 0;
                        for (int i = 0; i < 8; i++) l = (l << 8) | (in.read() & 0xff);
                        len = (int) l;
                    }
                    byte[] mask = null;
                    if (masked) {
                        mask = readBytes(4);
                    }
                    byte[] payload = readBytes(len);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                    }
                    if (op == 8) {
                        close();
                        break;
                    }
                    if (op == 9) {
                        sendFrame(0xA, payload);
                        continue;
                    }
                    if (op == 0xA) continue;
                    if (op == 1 || op == 2 || op == 0) {
                        frags.add(payload);
                        if (fin) {
                            ByteArrayOutputStream full = new ByteArrayOutputStream();
                            for (byte[] f : frags) full.write(f, 0, f.length);
                            frags.clear();
                            onMessage(this, new String(full.toByteArray(), StandardCharsets.UTF_8));
                        }
                    }
                }
            } catch (IOException ignored) {
            } finally {
                closed = true;
                onClose(this);
                try { socket.close(); } catch (IOException ignored) { }
            }
        }

        private byte[] readBytes(int n) throws IOException {
            byte[] b = new byte[n];
            int off = 0;
            while (off < n) {
                int r = in.read(b, off, n - off);
                if (r < 0) throw new EOFException();
                off += r;
            }
            return b;
        }

        synchronized void send(String s) {
            if (closed) return;
            try {
                sendFrame(0x1, s.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                close();
            }
        }

        private synchronized void sendFrame(int op, byte[] payload) throws IOException {
            OutputStream out = socket.getOutputStream();
            int len = payload.length;
            if (len < 126) {
                out.write(0x80 | op);
                out.write(len);
            } else if (len < 65536) {
                out.write(0x80 | op);
                out.write(126);
                out.write((len >> 8) & 0xff);
                out.write(len & 0xff);
            } else {
                out.write(0x80 | op);
                out.write(127);
                for (int i = 7; i >= 0; i--) out.write((int) ((len >> (8 * i)) & 0xff));
            }
            out.write(payload);
            out.flush();
        }

        void close() {
            if (closed) return;
            closed = true;
            try {
                sendFrame(0x8, new byte[0]);
            } catch (IOException ignored) { }
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ---------------- protocol handling ----------------

    private void onMessage(WSConn c, String raw) {
        Map<String, Object> m = parseJsonObject(raw);
        if (m == null) return;
        Object t = m.get("t");
        if ("hello".equals(t)) {
            String role = str(m.get("role"));
            String code = str(m.get("room")).toUpperCase(Locale.US);
            if ("display".equals(role)) {
                Room room = code.isEmpty() ? null : rooms.get(code);
                if (room == null) room = createRoom(code.isEmpty() ? null : code);
                synchronized (room) {
                    if (room.display != null && room.display != c) {
                        room.display.close();
                    }
                    room.display = c;
                    room.deadAt = 0;
                    c.room = room;
                    c.send("{\"t\":\"welcome\",\"role\":\"display\",\"room\":\"" + room.code + "\",\"w\":" + W + ",\"h\":" + H + "}");
                }
            } else if ("remote".equals(role)) {
                Room room = rooms.get(code);
                if (room == null) {
                    c.send("{\"t\":\"err\",\"msg\":\"Room not found. Check the 4-letter code on the TV.\"}");
                    return;
                }
                synchronized (room) {
                    room.remotes.add(c);
                    c.room = room;
                    c.you = room.remotes.size() == 1 ? 1 : room.remotes.size() == 2 ? 2 : 0;
                    c.send("{\"t\":\"welcome\",\"role\":\"remote\",\"room\":\"" + room.code + "\",\"w\":" + W + ",\"h\":" + H
                            + ",\"you\":" + c.you + ",\"mode\":" + room.mode + "}");
                }
            }
            return;
        }
        Room room = c.room;
        if (room == null) return;
        synchronized (room) {
            if ("m".equals(t) && (m.get("m") instanceof Number)
                    && (((Number) m.get("m")).intValue() == 1 || ((Number) m.get("m")).intValue() == 2)
                    && ("lobby".equals(room.status) || "over".equals(room.status))) {
                room.mode = ((Number) m.get("m")).intValue();
            } else if ("i".equals(t) && m.get("x") instanceof Number) {
                double x = clamp(((Number) m.get("x")).doubleValue(), 0, 1);
                if (room.mode == 2) {
                    if (c.you == 1) room.t1 = x;
                    else if (c.you == 2) room.t2 = x;
                } else {
                    room.target = x;
                }
            } else if ("a".equals(t)) {
                String a = str(m.get("a"));
                if ("start".equals(a) && ("lobby".equals(room.status) || "over".equals(room.status))) {
                    startGame(room);
                } else if ("restart".equals(a) && !"lobby".equals(room.status)) {
                    startGame(room);
                }
            }
        }
    }

    private void onClose(WSConn c) {
        Room room = c.room;
        if (room == null) return;
        synchronized (room) {
            if (room.display == c) {
                room.display = null;
                room.deadAt = System.currentTimeMillis();
            }
            room.remotes.remove(c);
            if (room.display == null && room.remotes.isEmpty()) {
                room.deadAt = System.currentTimeMillis();
            }
        }
    }

    // ---------------- game simulation (port of server.js) ----------------

    private static class Ball {
        double x, y, vx, vy;
    }

    private static class Room {
        final String code;
        WSConn display;
        final Set<WSConn> remotes = ConcurrentHashMap.newKeySet();
        int mode = 1; // 1 = bottom paddle, 2 = side paddles (P1 left, P2 right)
        double target = 0.5;
        double paddle = 0.5;
        double t1 = 0.5, t2 = 0.5, p1 = 0.5, p2 = 0.5;
        Ball ball;
        int score;
        int combo;
        int lives = 3;
        int score2;
        int combo2;
        int lives2 = 3;
        int level = 1;
        int hits;
        String status = "lobby";
        double countdown;
        int best;
        long deadAt;

        Room(String code) {
            this.code = code;
        }
    }

    private static double clamp(double v, double a, double b) {
        return v < a ? a : v > b ? b : v;
    }

    private static int[] levelCfg(Room room) {
        return LEVELS[Math.min(room.level, LEVELS.length) - 1];
    }

    private static int paddleW(Room room) {
        return levelCfg(room)[0];
    }

    private static double paddleX(Room room) {
        double pw = paddleW(room);
        return pw / 2.0 + room.paddle * (W - pw);
    }

    private static double paddleY(Room room, double p) {
        double ph = paddleW(room);
        return ph / 2.0 + p * (H - ph);
    }

    private Room createRoom(String code) {
        if (code == null || code.isEmpty()) {
            String c;
            do {
                StringBuilder sb = new StringBuilder(4);
                java.util.Random r = new java.util.Random();
                for (int i = 0; i < 4; i++) sb.append(ALPHABET.charAt(r.nextInt(ALPHABET.length())));
                c = sb.toString();
            } while (rooms.containsKey(c));
            code = c;
        }
        Room room = new Room(code);
        rooms.put(code, room);
        return room;
    }

    private void startGame(Room room) {
        room.score = 0;
        room.combo = 0;
        room.lives = 3;
        room.score2 = 0;
        room.combo2 = 0;
        room.lives2 = 3;
        room.level = 1;
        room.hits = 0;
        room.p1 = 0.5;
        room.p2 = 0.5;
        room.t1 = 0.5;
        room.t2 = 0.5;
        room.status = "serve";
        room.countdown = 1.4;
        room.ball = new Ball();
        if (room.mode == 2) {
            room.ball.x = W / 2.0;
            room.ball.y = H / 2.0;
        } else {
            room.ball.x = paddleX(room);
            room.ball.y = PADDLE_Y - BALL_R - 2;
        }
        sendEvent(room, "start", 0, 0, 0, 0, 0);
        sendEvent(room, "level", 0, 0, 1, 0, 0);
    }

    private void launch(Room room) {
        // 2P serves more sideways so rallies cross the screen; 1P serves upward
        double spread = room.mode == 2 ? 1.6 : 1.0;
        double angle = -Math.PI / 2 + (Math.random() * spread - spread / 2);
        double speed = levelCfg(room)[1];
        room.ball.vx = Math.cos(angle) * speed;
        room.ball.vy = Math.sin(angle) * speed;
        room.status = "play";
    }

    private void step(Room room, double dt) {
        double k = Math.min(1, 24 * dt);
        if (room.mode == 2) {
            room.p1 += (clamp(room.t1, 0, 1) - room.p1) * k;
            room.p2 += (clamp(room.t2, 0, 1) - room.p2) * k;
        } else {
            room.paddle += (clamp(room.target, 0, 1) - room.paddle) * k;
        }

        if ("serve".equals(room.status)) {
            room.countdown -= dt;
            if (room.ball != null) {
                if (room.mode == 2) {
                    room.ball.x = W / 2.0;
                    room.ball.y = H / 2.0;
                } else {
                    room.ball.x = paddleX(room);
                }
            }
            if (room.countdown <= 0) launch(room);
            return;
        }
        if (!"play".equals(room.status) || room.ball == null) return;

        if (room.mode == 2) step2(room, dt);
        else step1(room, dt);
    }

    // ---- 1-player mode: paddle at the bottom ----
    private void step1(Room room, double dt) {
        Ball b = room.ball;
        b.x += b.vx * dt;
        b.y += b.vy * dt;

        if (b.x - BALL_R < 0) {
            b.x = BALL_R;
            b.vx = Math.abs(b.vx);
            sendEvent(room, "wall", b.x, b.y, 0, 0, 0);
        }
        if (b.x + BALL_R > W) {
            b.x = W - BALL_R;
            b.vx = -Math.abs(b.vx);
            sendEvent(room, "wall", b.x, b.y, 0, 0, 0);
        }
        if (b.y - BALL_R < 0) {
            b.y = BALL_R;
            b.vy = Math.abs(b.vy);
            sendEvent(room, "top", b.x, b.y, 0, 0, 0);
        }

        double px = paddleX(room);
        double pw = paddleW(room);
        if (b.vy > 0 && b.y + BALL_R >= PADDLE_Y && b.y - BALL_R <= PADDLE_Y + PADDLE_H
                && Math.abs(b.x - px) <= pw / 2.0 + BALL_R) {
            double off = clamp((b.x - px) / (pw / 2.0), -1, 1);
            double speed = Math.min(Math.hypot(b.vx, b.vy) * 1.055, 1700);
            double angle = -Math.PI / 2 + off * (Math.PI / 3);
            b.vx = Math.cos(angle) * speed;
            b.vy = Math.sin(angle) * speed;
            b.y = PADDLE_Y - BALL_R - 0.5;
            room.combo += 1;
            int pts = 10 * room.combo;
            room.score += pts;
            sendEvent(room, "paddle", b.x, b.y, room.combo, pts, 1);
            room.hits += 1;
            int newLevel = Math.min(1 + room.hits / LEVEL_UP_EVERY, LEVELS.length);
            if (newLevel != room.level) {
                room.level = newLevel;
                sendEvent(room, "level", 0, 0, newLevel, 0, 0);
            }
        }

        if (b.y - BALL_R > H) {
            room.lives -= 1;
            room.combo = 0;
            sendEvent(room, "life", b.x, H - 40, 1, 0, 0);
            if (room.lives <= 0) {
                room.status = "over";
                room.ball = null;
                if (room.score > room.best) room.best = room.score;
                sendEvent(room, "over", room.score, room.best, 1, 0, 0);
            } else {
                room.status = "serve";
                room.countdown = 1.4;
                room.ball = new Ball();
                room.ball.x = px;
                room.ball.y = PADDLE_Y - BALL_R - 2;
            }
        }
    }

    // ---- 2-player mode: paddles on left (P1) and right (P2) ----
    private void step2(Room room, double dt) {
        Ball b = room.ball;
        double ph = paddleW(room);
        b.x += b.vx * dt;
        b.y += b.vy * dt;

        if (b.y - BALL_R < 0) {
            b.y = BALL_R;
            b.vy = Math.abs(b.vy);
            sendEvent(room, "wall", b.x, b.y, 0, 0, 0);
        }
        if (b.y + BALL_R > H) {
            b.y = H - BALL_R;
            b.vy = -Math.abs(b.vy);
            sendEvent(room, "wall", b.x, b.y, 0, 0, 0);
        }

        double py1 = paddleY(room, room.p1);
        if (b.vx < 0 && b.x - BALL_R <= PWT && Math.abs(b.y - py1) <= ph / 2.0 + BALL_R) {
            hitSide(room, b, 1, py1, ph, +1);
        }
        double py2 = paddleY(room, room.p2);
        if (b.vx > 0 && b.x + BALL_R >= W - PWT && Math.abs(b.y - py2) <= ph / 2.0 + BALL_R) {
            hitSide(room, b, 2, py2, ph, -1);
        }

        if (b.x + BALL_R < 0) loseLife2(room, 1);
        else if (b.x - BALL_R > W) loseLife2(room, 2);
    }

    private void hitSide(Room room, Ball b, int pl, double py, double ph, int dir) {
        double off = clamp((b.y - py) / (ph / 2.0), -1, 1);
        double speed = Math.min(Math.hypot(b.vx, b.vy) * 1.055, 1700);
        int pts;
        int cb;
        if (pl == 1) {
            room.combo += 1;
            cb = room.combo;
            pts = 10 * cb;
            room.score += pts;
            b.x = PWT + BALL_R + 0.5;
        } else {
            room.combo2 += 1;
            cb = room.combo2;
            pts = 10 * cb;
            room.score2 += pts;
            b.x = W - PWT - BALL_R - 0.5;
        }
        double newVy = clamp(b.vy + off * speed * 0.55, -speed * 0.75, speed * 0.75);
        b.vy = newVy;
        b.vx = dir * Math.sqrt(Math.max(speed * speed - newVy * newVy, speed * speed * 0.4));
        room.hits += 1;
        sendEvent(room, "paddle", b.x, b.y, cb, pts, pl);
        int newLevel = Math.min(1 + room.hits / LEVEL_UP_EVERY, LEVELS.length);
        if (newLevel != room.level) {
            room.level = newLevel;
            sendEvent(room, "level", 0, 0, newLevel, 0, 0);
        }
    }

    private void loseLife2(Room room, int pl) {
        if (pl == 1) {
            room.lives -= 1;
            room.combo = 0;
        } else {
            room.lives2 -= 1;
            room.combo2 = 0;
        }
        sendEvent(room, "life", pl == 1 ? 40 : W - 40, room.ball != null ? room.ball.y : H / 2.0, pl, 0, 0);
        boolean over = (pl == 1 && room.lives <= 0) || (pl == 2 && room.lives2 <= 0);
        if (over) {
            room.status = "over";
            room.ball = null;
            int win = pl == 1 ? 2 : 1;
            int total = room.score + room.score2;
            if (total > room.best) room.best = total;
            sendEvent(room, "over", total, room.best, win, 0, 0);
        } else {
            room.status = "serve";
            room.countdown = 1.4;
            room.ball = new Ball();
            room.ball.x = W / 2.0;
            room.ball.y = H / 2.0;
        }
    }

    private String stateMsg(Room r) {
        String b = r.ball == null ? "null" : "[" + Math.round(r.ball.x) + "," + Math.round(r.ball.y) + "]";
        String bv = r.ball == null ? "null" : "[" + Math.round(r.ball.vx) + "," + Math.round(r.ball.vy) + "]";
        return "{\"t\":\"s\",\"st\":\"" + r.status + "\",\"sc\":" + r.score + ",\"cb\":" + r.combo
                + ",\"lv\":" + r.lives + ",\"lvl\":" + r.level + ",\"pw\":" + paddleW(r)
                + ",\"mode\":" + r.mode
                + ",\"b\":" + b + ",\"bv\":" + bv + ",\"p\":" + fmt(r.paddle, 4)
                + ",\"p1\":" + fmt(r.p1, 4) + ",\"p2\":" + fmt(r.p2, 4)
                + ",\"sc2\":" + r.score2 + ",\"lv2\":" + r.lives2
                + ",\"cd\":" + fmt(r.countdown, 2) + ",\"best\":" + r.best + "}";
    }

    private static String fmt(double v, int digits) {
        return String.format(Locale.US, "%." + digits + "f", v);
    }

    private void sendTo(Room room, String msg) {
        if (room.display != null && !room.display.closed) room.display.send(msg);
        for (WSConn r : room.remotes) {
            if (!r.closed) r.send(msg);
        }
    }

    private void sendEvent(Room room, String k, double x, double y, int a, int b, int c) {
        StringBuilder sb = new StringBuilder("{\"t\":\"e\",\"k\":\"").append(k).append("\"");
        if (k.equals("wall") || k.equals("top")) {
            sb.append(",\"x\":").append(Math.round(x)).append(",\"y\":").append(Math.round(y));
        } else if (k.equals("life")) {
            sb.append(",\"x\":").append(Math.round(x)).append(",\"y\":").append(Math.round(y))
              .append(",\"pl\":").append(a);
        } else if (k.equals("paddle")) {
            sb.append(",\"x\":").append(Math.round(x)).append(",\"y\":").append(Math.round(y))
              .append(",\"cb\":").append(a).append(",\"pts\":").append(b).append(",\"pl\":").append(c);
        } else if (k.equals("over")) {
            sb.append(",\"score\":").append((int) x).append(",\"best\":").append((int) y)
              .append(",\"win\":").append(a);
        } else if (k.equals("level")) {
            sb.append(",\"lvl\":").append(a);
        }
        sb.append("}");
        sendTo(room, sb.toString());
    }

    private void tickAll() {
        long now = System.currentTimeMillis();
        for (Room room : rooms.values()) {
            synchronized (room) {
                step(room, TICK_MS / 1000.0);
                sendTo(room, stateMsg(room));
            }
            if (room.display == null && room.remotes.isEmpty() && room.deadAt > 0 && now - room.deadAt > ROOM_TTL_MS) {
                rooms.remove(room.code);
            }
        }
    }

    // ---------------- UDP discovery responder ----------------

    private void startDiscovery() {
        try {
            udpSocket = new DatagramSocket(DISCOVERY_UDP_PORT);
        } catch (SocketException e) {
            return; // discovery is best-effort
        }
        Thread t = new Thread(() -> {
            byte[] buf = new byte[256];
            while (running) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    udpSocket.receive(p);
                    String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                    if (msg.startsWith("NEONBOUNCE_DISCOVER")) {
                        String ip = localIpv4();
                        if (ip == null) continue;
                        String reply = DISCOVER_REPLY_PREFIX + ip + " " + httpPort + " Neon Bounce TV";
                        byte[] rb = reply.getBytes(StandardCharsets.UTF_8);
                        udpSocket.send(new DatagramPacket(rb, rb.length, p.getAddress(), p.getPort()));
                    }
                } catch (IOException e) {
                    break;
                }
            }
        }, "nb-udp");
        t.setDaemon(true);
        t.start();
    }

    public static String localIpv4() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (SocketException ignored) { }
        return null;
    }

    // ---------------- helpers: sha1, base64, mini JSON ----------------

    private static byte[] sha1(byte[] d) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(d);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String b64(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d.length; i += 3) {
            int b0 = d[i] & 0xff;
            int b1 = i + 1 < d.length ? d[i + 1] & 0xff : 0;
            int b2 = i + 2 < d.length ? d[i + 2] & 0xff : 0;
            sb.append(B64[b0 >> 2]);
            sb.append(B64[((b0 & 3) << 4) | (b1 >> 4)]);
            sb.append(i + 1 < d.length ? B64[((b1 & 15) << 2) | (b2 >> 6)] : '=');
            sb.append(i + 2 < d.length ? B64[b2 & 63] : '=');
        }
        return sb.toString();
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    /** Minimal parser for flat JSON objects: {"k": "v"|number|true|false|null, ...} */
    static Map<String, Object> parseJsonObject(String s) {
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            int[] i = {0};
            skipWs(s, i);
            if (i[0] >= s.length() || s.charAt(i[0]) != '{') return null;
            i[0]++;
            skipWs(s, i);
            if (i[0] < s.length() && s.charAt(i[0]) == '}') return out;
            while (i[0] < s.length()) {
                skipWs(s, i);
                String key = parseString(s, i);
                if (key == null) return null;
                skipWs(s, i);
                if (i[0] >= s.length() || s.charAt(i[0]) != ':') return null;
                i[0]++;
                skipWs(s, i);
                Object val = parseValue(s, i);
                if (val == null && i[0] < 0) return null;
                out.put(key, val);
                skipWs(s, i);
                if (i[0] < s.length() && s.charAt(i[0]) == ',') {
                    i[0]++;
                    continue;
                }
                if (i[0] < s.length() && s.charAt(i[0]) == '}') {
                    return out;
                }
                return null;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void skipWs(String s, int[] i) {
        while (i[0] < s.length() && Character.isWhitespace(s.charAt(i[0]))) i[0]++;
    }

    private static String parseString(String s, int[] i) {
        if (i[0] >= s.length() || s.charAt(i[0]) != '"') return null;
        i[0]++;
        StringBuilder sb = new StringBuilder();
        while (i[0] < s.length()) {
            char c = s.charAt(i[0]++);
            if (c == '"') return sb.toString();
            if (c == '\\' && i[0] < s.length()) {
                char e = s.charAt(i[0]++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    default: sb.append(e);
                }
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static Object parseValue(String s, int[] i) {
        skipWs(s, i);
        if (i[0] >= s.length()) return null;
        char c = s.charAt(i[0]);
        if (c == '"') return parseString(s, i);
        if (c == 't' && s.startsWith("true", i[0])) { i[0] += 4; return Boolean.TRUE; }
        if (c == 'f' && s.startsWith("false", i[0])) { i[0] += 5; return Boolean.FALSE; }
        if (c == 'n' && s.startsWith("null", i[0])) { i[0] += 4; return null; }
        int start = i[0];
        while (i[0] < s.length() && "-+0123456789.eE".indexOf(s.charAt(i[0])) >= 0) i[0]++;
        if (i[0] == start) { i[0] = -1; return null; }
        try {
            return Double.parseDouble(s.substring(start, i[0]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---------------- JVM test entry point ----------------

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_HTTP_PORT;
        File root = new File(args.length > 1 ? args[1] : "public");
        MiniServer server = new MiniServer(path -> {
            File f = new File(root, path.substring(1));
            if (!f.getCanonicalPath().startsWith(root.getCanonicalPath()) || !f.isFile()) {
                throw new IOException("not found: " + path);
            }
            byte[] data = new byte[(int) f.length()];
            try (FileInputStream fis = new FileInputStream(f)) {
                int off = 0;
                while (off < data.length) {
                    int r = fis.read(data, off, data.length - off);
                    if (r < 0) break;
                    off += r;
                }
            }
            return data;
        });
        int actual = server.start(port);
        System.out.println("MiniServer listening on port " + actual + " serving " + root.getAbsolutePath());
        Thread.sleep(Long.MAX_VALUE);
    }
}
