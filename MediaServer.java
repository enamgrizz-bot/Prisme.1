package com.prisme.player;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mini serveur HTTP local (127.0.0.1) qui diffuse les vidéos avec prise en charge
 * des requêtes "Range" : indispensable pour avancer/reculer dans une vidéo.
 */
public class MediaServer {

    public interface Source {
        /** Taille en octets, ou -1 si inconnue. */
        long length() throws IOException;

        /** Flux positionné à l'octet offset. */
        InputStream open(long offset) throws IOException;

        String mime();
    }

    private final String token = UUID.randomUUID().toString().replace("-", "");
    private final Map<String, Source> sources = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "prisme-media");
        t.setDaemon(true);
        return t;
    });
    private ServerSocket server;

    public synchronized void start() throws IOException {
        if (server != null) return;
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::acceptLoop, "prisme-accept");
        t.setDaemon(true);
        t.start();
    }

    public synchronized boolean isRunning() {
        return server != null && !server.isClosed();
    }

    public synchronized String register(String id, Source source) {
        sources.put(id, source);
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + token + "/" + id;
    }

    public synchronized void stop() {
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        server = null;
    }

    private void acceptLoop() {
        ServerSocket s = server;
        while (s != null && !s.isClosed()) {
            try {
                final Socket c = s.accept();
                pool.execute(() -> handle(c));
            } catch (IOException e) {
                break;
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int ch;
        while ((ch = in.read()) != -1) {
            if (ch == '\n') break;
            if (ch != '\r') b.write(ch);
            if (b.size() > 8192) return null;
        }
        if (ch == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private void handle(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String req = readLine(in);
            if (req == null) return;
            String[] p = req.split(" ");
            Map<String, String> h = new HashMap<>();
            String line;
            int n = 0;
            while ((line = readLine(in)) != null && !line.isEmpty() && n++ < 64) {
                int i = line.indexOf(':');
                if (i > 0) h.put(line.substring(0, i).trim().toLowerCase(Locale.ROOT), line.substring(i + 1).trim());
            }
            if (p.length < 2) {
                reply(out, 400, "Bad Request", null);
                return;
            }
            String method = p[0];
            if ("OPTIONS".equals(method)) {
                reply(out, 204, "No Content", null);
                return;
            }
            boolean head = "HEAD".equals(method);
            if (!head && !"GET".equals(method)) {
                reply(out, 405, "Method Not Allowed", null);
                return;
            }

            String path = p[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String[] parts = path.split("/");
            if (parts.length != 3 || !token.equals(parts[1])) {
                reply(out, 404, "Not Found", null);
                return;
            }
            Source src = sources.get(parts[2]);
            if (src == null) {
                reply(out, 404, "Not Found", null);
                return;
            }

            long len;
            try {
                len = src.length();
            } catch (IOException e) {
                reply(out, 404, "Not Found", null);
                return;
            }

            long start = 0;
            long end = len - 1;
            boolean partial = false;
            String r = h.get("range");
            if (r != null && r.startsWith("bytes=") && len >= 0) {
                String spec = r.substring(6).split(",")[0].trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    try {
                        if (a.isEmpty()) {
                            long suffix = Long.parseLong(b);
                            if (suffix <= 0) {
                                range416(out, len);
                                return;
                            }
                            start = Math.max(0, len - suffix);
                            end = len - 1;
                        } else {
                            start = Long.parseLong(a);
                            end = b.isEmpty() ? len - 1 : Math.min(Long.parseLong(b), len - 1);
                        }
                        if (start > end || start >= len) {
                            range416(out, len);
                            return;
                        }
                        partial = true;
                    } catch (NumberFormatException e) {
                        start = 0;
                        end = len - 1;
                        partial = false;
                    }
                }
            }

            StringBuilder hd = new StringBuilder();
            hd.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            hd.append("Content-Type: ").append(src.mime()).append("\r\n");
            hd.append("Accept-Ranges: bytes\r\n");
            if (len >= 0) hd.append("Content-Length: ").append(len == 0 ? 0 : end - start + 1).append("\r\n");
            if (partial) hd.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(len).append("\r\n");
            hd.append(cors());
            hd.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
            out.write(hd.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            if (head || len == 0) return;

            try (InputStream is = src.open(start)) {
                byte[] buf = new byte[64 * 1024];
                long left = len >= 0 ? end - start + 1 : Long.MAX_VALUE;
                while (left > 0) {
                    int k = is.read(buf, 0, (int) Math.min(buf.length, left));
                    if (k < 0) break;
                    out.write(buf, 0, k);
                    left -= k;
                }
                out.flush();
            }
        } catch (IOException ignored) {
            // le lecteur a fermé la connexion (avance rapide, changement de vidéo) : normal
        }
    }

    private static String cors() {
        return "Access-Control-Allow-Origin: *\r\n"
            + "Access-Control-Allow-Headers: Range\r\n"
            + "Access-Control-Expose-Headers: Content-Range, Accept-Ranges, Content-Length\r\n";
    }

    private static void reply(OutputStream out, int code, String msg, String extra) throws IOException {
        String h = "HTTP/1.1 " + code + " " + msg + "\r\nContent-Length: 0\r\n" + cors()
            + (extra == null ? "" : extra) + "Connection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void range416(OutputStream out, long len) throws IOException {
        reply(out, 416, "Range Not Satisfiable", "Content-Range: bytes */" + len + "\r\n");
    }
}
