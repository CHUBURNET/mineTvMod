package org.chubur.mineTV.media;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A minimal HTTP/1.1 server for the player stress tests: files of one folder (keep-alive, {@code Range}, 0–15 ms
 * delay per request) and live HLS media playlists that grow with real time and can end.
 *
 * <p>Not {@code com.sun.net.httpserver}: it keeps every connection a client dropped in the middle of a response in
 * {@code ServerImpl.allConnections} with its 128 kB write buffer (518 of them after 150 player cycles), which
 * filled the 512 MB test heap although the sockets were closed.
 *
 * <p>Live: {@link #startLive} registers a stream whose segments are the files {@code <folder>/<i % count>.ts}, one
 * per {@code segmentMs}, each published when it is complete, with a program date time; the playlist lists the
 * newest six. {@link #endLive} appends {@code #EXT-X-ENDLIST} after the segments published so far, as a live
 * event that ends. Its URL is {@code /live/<id>/<folder>.m3u8}, so the video and the audio rendition of one stream
 * share the timing.
 */
final class LocalMediaServer implements AutoCloseable {

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");
    private static final Pattern LIVE = Pattern.compile("/live/(\\d+)/([a-z0-9]+)\\.m3u8");

    private final Path dir;
    private final ServerSocket socket = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final Map<Long, Live> lives = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong(1);

    /** One live stream: segment i starts at {@code firstPdtMs + i * segmentMs}. */
    private static final class Live {
        final long firstPdtMs;
        final int segmentMs;
        final int count;
        volatile int endAfter = Integer.MAX_VALUE; // index of the last segment, once ended

        Live(long firstPdtMs, int segmentMs, int count) {
            this.firstPdtMs = firstPdtMs;
            this.segmentMs = segmentMs;
            this.count = count;
        }
    }

    LocalMediaServer(Path dir) throws IOException {
        this.dir = dir;
        Thread t = new Thread(this::accept, "stress-http-accept");
        t.setDaemon(true);
        t.start();
    }

    int port() {
        return socket.getLocalPort();
    }

    /**
     * @param historyMs how long the stream has been running already
     * @param segmentMs segment duration
     * @param count     segment files per folder
     * @return the stream id for {@code /live/<id>/<folder>.m3u8}
     */
    long startLive(long historyMs, int segmentMs, int count) {
        long id = ids.getAndIncrement();
        lives.put(id, new Live(System.currentTimeMillis() - historyMs, segmentMs, count));
        return id;
    }

    /** Ends a live stream after the segments published so far. */
    void endLive(long id) {
        Live l = lives.get(id);
        if (l != null) {
            l.endAfter = Math.max(0, published(l) - 1);
        }
    }

    /** Forgets a stream (its playlist answers 404 afterwards). */
    void dropLive(long id) {
        lives.remove(id);
    }

    private static int published(Live l) {
        return (int) ((System.currentTimeMillis() - l.firstPdtMs) / l.segmentMs); // complete segments
    }

    /** @return the media playlist of a live stream now, or null */
    private String livePlaylist(long id, String folder) {
        Live l = lives.get(id);
        if (l == null) {
            return null;
        }
        int last = l.endAfter == Integer.MAX_VALUE ? published(l) - 1 : Math.min(published(l) - 1, l.endAfter);
        int first = Math.max(0, last - 5);
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:")
                .append((l.segmentMs + 999) / 1000).append("\n#EXT-X-MEDIA-SEQUENCE:").append(first)
                .append("\n#EXT-X-DISCONTINUITY-SEQUENCE:").append(first / l.count).append('\n');
        for (int i = first; i <= last; i++) {
            if (i > first && i % l.count == 0) {
                b.append("#EXT-X-DISCONTINUITY\n"); // the files start over: their timestamps jump back
            }
            b.append("#EXT-X-PROGRAM-DATE-TIME:")
                    .append(java.time.Instant.ofEpochMilli(l.firstPdtMs + (long) i * l.segmentMs)).append('\n')
                    .append(String.format(java.util.Locale.ROOT, "#EXTINF:%.3f,%n", l.segmentMs / 1000.0))
                    .append("/").append(folder).append("/").append(i % l.count).append(".ts\n");
        }
        if (l.endAfter != Integer.MAX_VALUE && last >= l.endAfter) {
            b.append("#EXT-X-ENDLIST\n");
        }
        return b.toString();
    }

    private void accept() {
        while (!socket.isClosed()) {
            try {
                Socket c = socket.accept();
                open.add(c);
                Thread t = new Thread(() -> connection(c), "stress-http");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return; // closed
            }
        }
    }

    private void connection(Socket c) {
        try (c; InputStream in = new java.io.BufferedInputStream(c.getInputStream());
             OutputStream out = new java.io.BufferedOutputStream(c.getOutputStream(), 64 << 10)) {
            while (true) {
                String request = line(in);
                if (request == null || request.isEmpty()) {
                    return;
                }
                String range = null;
                for (String h = line(in); h != null && !h.isEmpty(); h = line(in)) {
                    int colon = h.indexOf(':');
                    if (colon > 0 && h.substring(0, colon).strip().equalsIgnoreCase("range")) {
                        range = h.substring(colon + 1).strip();
                    }
                }
                String[] parts = request.split(" ");
                respond(parts[0], parts.length > 1 ? parts[1] : "/", range, out);
                out.flush();
            }
        } catch (IOException e) {
            // the player closed the connection
        } finally {
            open.remove(c);
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int ch = in.read(); ch >= 0; ch = in.read()) {
            if (ch == '\n') {
                return b.toString().strip();
            }
            b.append((char) ch);
        }
        return b.isEmpty() ? null : b.toString();
    }

    private void respond(String method, String target, String range, OutputStream out) throws IOException {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(16));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String path = URI.create(target).getPath();
        Matcher live = LIVE.matcher(path);
        if (live.matches()) {
            String text = livePlaylist(Long.parseLong(live.group(1)), live.group(2));
            if (text == null) {
                head(out, "404 Not Found", 0, null, null);
                return;
            }
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            head(out, "200 OK", body.length, "application/vnd.apple.mpegurl", null);
            if (!"HEAD".equals(method)) {
                out.write(body);
            }
            return;
        }
        Path f = dir.resolve(path.substring(1)).normalize();
        if (!f.startsWith(dir) || !Files.isRegularFile(f)) {
            head(out, "404 Not Found", 0, null, null);
            return;
        }
        long size = Files.size(f);
        String name = f.getFileName().toString();
        String type = name.endsWith(".m3u8") ? "application/vnd.apple.mpegurl"
                : name.endsWith(".ts") ? "video/mp2t" : "video/mp4";
        long from = 0;
        long to = size - 1;
        String status = "200 OK";
        String contentRange = null;
        Matcher m = range == null ? null : RANGE.matcher(range);
        if (m != null && m.matches()) {
            from = Long.parseLong(m.group(1));
            if (!m.group(2).isEmpty()) {
                to = Math.min(to, Long.parseLong(m.group(2)));
            }
            if (from >= size) {
                head(out, "416 Range Not Satisfiable", 0, null, "bytes */" + size);
                return;
            }
            status = "206 Partial Content";
            contentRange = "bytes " + from + "-" + to + "/" + size;
        }
        long len = to - from + 1;
        head(out, status, len, type, contentRange);
        if ("HEAD".equals(method)) {
            return;
        }
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(f.toFile(), "r")) {
            file.seek(from);
            byte[] buf = new byte[64 << 10];
            for (long left = len; left > 0; ) {
                int n = file.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) {
                    throw new IOException("file shrank");
                }
                out.write(buf, 0, n);
                left -= n;
            }
        }
    }

    private static void head(OutputStream out, String status, long length, String type, String contentRange)
            throws IOException {
        StringBuilder b = new StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
                .append("Content-Length: ").append(length).append("\r\nAccept-Ranges: bytes\r\n");
        if (type != null) {
            b.append("Content-Type: ").append(type).append("\r\n");
        }
        if (contentRange != null) {
            b.append("Content-Range: ").append(contentRange).append("\r\n");
        }
        out.write(b.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing anyway
        }
        for (Socket c : open) {
            try {
                c.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
    }
}
