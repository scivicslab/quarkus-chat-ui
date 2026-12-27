import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A stand-in for ComfyUI's API, for e2e/ImageWorkflowCheck.java (ImageBackendComfyUi_261223_oo01). One plain socket
 * server answers both HTTP and the WebSocket, as ComfyUI does on one port:
 *
 * <ul>
 *   <li>{@code POST /prompt}: keeps the body in {@code <dir>/prompt-<n>.json}, answers {@code {prompt_id}}, then runs
 *       4 steps, sending {@code progress} and a png preview frame on the client's WebSocket for each, and
 *       {@code executing} with no node at the end;</li>
 *   <li>{@code GET /history/<id>}: the run's output once it is over; {@code GET /view}: the output, a 64×64 png of
 *       one colour per run;</li>
 *   <li>{@code POST /upload/image}: keeps the body in {@code <dir>/upload-<n>.bin} and answers a name;</li>
 *   <li>{@code GET /ws?clientId=}: the WebSocket.</li>
 * </ul>
 *
 * <pre>java e2e/FakeComfyUiServer.java 28188 /tmp/fakecomfy</pre>
 *
 * A third argument gives the output's side in pixels in place of 64, e.g. 1024 as the real one draws (ResponsiveCheck).
 */
public class FakeComfyUiServer {

    static final Color[] COLOURS = {Color.RED, Color.BLUE, Color.GREEN, Color.ORANGE, Color.MAGENTA};
    static final Map<String, OutputStream> sockets = new ConcurrentHashMap<>();
    static final Map<String, Integer> finished = new ConcurrentHashMap<>();
    static final AtomicInteger prompts = new AtomicInteger();
    static final AtomicInteger uploads = new AtomicInteger();
    static Path dir;
    static int outputSize = 64;

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        dir = Path.of(args.length > 1 ? args[1] : "/tmp/fakecomfy");
        if (args.length > 2) outputSize = Integer.parseInt(args[2]);
        Files.createDirectories(dir);
        try (ServerSocket server = new ServerSocket(port)) {
            System.out.println("fake ComfyUI on " + port + ", keeping requests in " + dir);
            while (true) {
                Socket s = server.accept();
                Thread.ofVirtual().start(() -> serve(s));
            }
        }
    }

    static void serve(Socket s) {
        try {
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String requestLine = line(in);
            if (requestLine == null || requestLine.isEmpty()) { s.close(); return; }
            Map<String, String> headers = new HashMap<>();
            for (String h = line(in); h != null && !h.isEmpty(); h = line(in)) {
                int c = h.indexOf(':');
                if (c > 0) headers.put(h.substring(0, c).strip().toLowerCase(Locale.ROOT), h.substring(c + 1).strip());
            }
            String[] parts = requestLine.split(" ");
            String method = parts[0];
            String target = parts[1];
            byte[] body = in.readNBytes(Integer.parseInt(headers.getOrDefault("content-length", "0")));
            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";

            if (path.equals("/ws") && "websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                        (headers.get("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String clientId = param(query, "clientId");
                sockets.put(clientId, out);
                send(out, 0x1, ("{\"type\": \"status\", \"data\": {\"sid\": \"" + clientId + "\"}}").getBytes(StandardCharsets.UTF_8));
                // Read until the client goes; its frames are not needed.
                while (in.read() >= 0) { }
                sockets.remove(clientId);
                return;
            }
            if (method.equals("POST") && path.equals("/prompt")) {
                int n = prompts.incrementAndGet();
                String text = new String(body, StandardCharsets.UTF_8);
                Files.writeString(dir.resolve("prompt-" + n + ".json"), text);
                String id = "fake-prompt-" + n;
                Matcher m = Pattern.compile("\"client_id\"\\s*:\\s*\"([^\"]+)\"").matcher(text);
                String clientId = m.find() ? m.group(1) : "";
                reply(out, 200, "application/json", ("{\"prompt_id\": \"" + id + "\", \"number\": " + n + "}").getBytes());
                s.close();
                Thread.ofVirtual().start(() -> run(id, n, clientId));
                return;
            }
            if (method.equals("GET") && path.startsWith("/history/")) {
                String id = path.substring("/history/".length());
                Integer n = finished.get(id);
                String json = n == null ? "{}" : "{\"" + id + "\": {\"status\": {\"status_str\": \"success\", \"completed\": true},"
                        + " \"outputs\": {\"7\": {\"images\": [{\"filename\": \"fake_" + n + "_.png\", \"subfolder\": \"\", \"type\": \"output\"}]}}}}";
                reply(out, 200, "application/json", json.getBytes());
            } else if (method.equals("GET") && path.equals("/view")) {
                Matcher m = Pattern.compile("fake_(\\d+)_\\.png").matcher(param(query, "filename"));
                if (m.matches()) reply(out, 200, "image/png", png(Integer.parseInt(m.group(1)), outputSize));
                else reply(out, 404, "text/plain", "no such file".getBytes());
            } else if (method.equals("POST") && path.equals("/upload/image")) {
                int n = uploads.incrementAndGet();
                Files.write(dir.resolve("upload-" + n + ".bin"), body);
                reply(out, 200, "application/json", ("{\"name\": \"uploaded-" + n + ".png\", \"subfolder\": \"\", \"type\": \"input\"}").getBytes());
            } else {
                reply(out, 404, "text/plain", "not here".getBytes());
            }
            s.close();
        } catch (Exception e) {
            System.out.println("fake ComfyUI: " + e);
        }
    }

    /** Four steps, each a progress message and a preview, then the end. */
    static void run(String id, int n, String clientId) {
        try {
            Thread.sleep(300);
            for (int step = 1; step <= 4; step++) {
                OutputStream ws = sockets.get(clientId);
                if (ws != null) {
                    synchronized (ws) {
                        send(ws, 0x1, ("{\"type\": \"progress\", \"data\": {\"value\": " + step + ", \"max\": 4, \"prompt_id\": \""
                                + id + "\", \"node\": \"5\"}}").getBytes(StandardCharsets.UTF_8));
                        byte[] img = png(n, 16 * step);
                        byte[] frame = new byte[8 + img.length];
                        frame[3] = 1;
                        frame[7] = 2;
                        System.arraycopy(img, 0, frame, 8, img.length);
                        send(ws, 0x2, frame);
                    }
                }
                Thread.sleep(400);
            }
            finished.put(id, n);
            OutputStream ws = sockets.get(clientId);
            if (ws != null) {
                synchronized (ws) {
                    send(ws, 0x1, ("{\"type\": \"executing\", \"data\": {\"node\": null, \"prompt_id\": \"" + id + "\"}}")
                            .getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            System.out.println("fake ComfyUI run " + id + ": " + e);
            finished.put(id, n);
        }
    }

    static byte[] png(int n, int size) throws IOException {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Color c = COLOURS[(n - 1) % COLOURS.length];
        for (int x = 0; x < size; x++) for (int y = 0; y < size; y++) img.setRGB(x, y, c.getRGB());
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        ImageIO.write(img, "png", b);
        return b.toByteArray();
    }

    /** One unmasked frame from the server. */
    static void send(OutputStream out, int opcode, byte[] payload) throws IOException {
        out.write(0x80 | opcode);
        if (payload.length < 126) {
            out.write(payload.length);
        } else if (payload.length < 65536) {
            out.write(126);
            out.write(payload.length >>> 8);
            out.write(payload.length & 0xff);
        } else {
            out.write(127);
            for (int i = 7; i >= 0; i--) out.write((int) ((long) payload.length >>> (8 * i)) & 0xff);
        }
        out.write(payload);
        out.flush();
    }

    static void reply(OutputStream out, int code, String type, byte[] body) throws IOException {
        out.write(("HTTP/1.1 " + code + " X\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c < 0 && b.size() == 0) return null;
        return b.toString(StandardCharsets.UTF_8);
    }

    static String param(String query, String name) {
        for (String kv : query.split("&")) {
            int e = kv.indexOf('=');
            if (e > 0 && kv.substring(0, e).equals(name)) {
                return java.net.URLDecoder.decode(kv.substring(e + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }
}
