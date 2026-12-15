package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.chubur.mineTV.media.io.HttpSource;
import org.chubur.mineTV.media.resolve.Http;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** {@link HttpSource} against a local server: ranges, sub-ranges, seeks, servers without ranges, broken bodies. */
class HttpSourceTest {

    private static final byte[] DATA = new byte[1_000_000];
    private static HttpServer server;
    private static String base;
    private static final AtomicInteger requests = new AtomicInteger();
    private static final AtomicInteger breakNext = new AtomicInteger();

    @BeforeAll
    static void start() throws IOException {
        for (int i = 0; i < DATA.length; i++) {
            DATA[i] = (byte) (i * 31 + (i >> 8));
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Pattern range = Pattern.compile("bytes=(\\d+)-(\\d*)");
        server.createContext("/ranged", ex -> {
            requests.incrementAndGet();
            String r = ex.getRequestHeaders().getFirst("Range");
            int from = 0;
            int to = DATA.length - 1;
            int status = 200;
            if (r != null) {
                Matcher m = range.matcher(r);
                if (m.matches()) {
                    from = Integer.parseInt(m.group(1));
                    if (!m.group(2).isEmpty()) {
                        to = Math.min(to, Integer.parseInt(m.group(2)));
                    }
                    if (from >= DATA.length) {
                        ex.sendResponseHeaders(416, -1);
                        ex.close();
                        return;
                    }
                    status = 206;
                    ex.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + to + "/" + DATA.length);
                }
            }
            int len = to - from + 1;
            ex.sendResponseHeaders(status, len);
            try (OutputStream o = ex.getResponseBody()) {
                if (breakNext.getAndSet(0) > 0) {
                    o.write(DATA, from, len / 3); // then drop the connection
                    o.flush();
                    ex.getHttpContext().getServer();
                    throw new IOException("simulated break");
                }
                o.write(DATA, from, len);
            } catch (IOException e) {
                // the client sees a short body
            }
        });
        server.createContext("/plain", ex -> {
            requests.incrementAndGet();
            ex.sendResponseHeaders(200, DATA.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(DATA);
            } catch (IOException e) {
                // client closed early
            }
        });
        server.createContext("/missing", ex -> {
            ex.sendResponseHeaders(403, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    private static byte[] readAll(HttpSource s, int max) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        while (out.size() < max) {
            int n = s.read(b, 0, Math.min(b.length, max - out.size()));
            if (n < 0) {
                break;
            }
            out.write(b, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] slice(int from, int len) {
        byte[] r = new byte[len];
        System.arraycopy(DATA, from, r, 0, len);
        return r;
    }

    @Test
    void readsWholeResourceAndKnowsItsSize() throws Exception {
        try (HttpSource s = new HttpSource(base + "/ranged", Map.of(), 0, -1)) {
            assertEquals(DATA.length, s.size());
            assertArrayEquals(DATA, readAll(s, Integer.MAX_VALUE));
            assertEquals(-1, s.read(new byte[10], 0, 10));
        }
    }

    @Test
    void seeksBySkippingOrByNewRequest() throws Exception {
        try (HttpSource s = new HttpSource(base + "/ranged", Map.of(), 0, -1)) {
            assertArrayEquals(slice(0, 1000), readAll(s, 1000));
            int before = requests.get();
            s.seek(100_000); // within the skip limit: same connection
            assertArrayEquals(slice(100_000, 500), readAll(s, 500));
            assertEquals(before, requests.get());
            s.seek(800_000); // far: new range request
            assertArrayEquals(slice(800_000, 500), readAll(s, 500));
            s.seek(10); // backwards: new request
            assertArrayEquals(slice(10, 50), readAll(s, 50));
            assertEquals(before + 2, requests.get());
            s.seek(DATA.length + 5); // past the end
            assertEquals(-1, s.read(new byte[4], 0, 4));
        }
    }

    @Test
    void readsInBoundedChunks() throws Exception {
        int before = requests.get();
        try (HttpSource s = new HttpSource(base + "/ranged", Map.of(), 0, -1).chunk(100_000)) {
            assertArrayEquals(DATA, readAll(s, Integer.MAX_VALUE));
            assertEquals(DATA.length, s.size());
        }
        assertEquals(before + 10, requests.get(), "1 MB in 100 kB requests");
        try (HttpSource s = new HttpSource(base + "/ranged", Map.of(), 50_000, 50_000 + 250_000).chunk(100_000)) {
            assertArrayEquals(slice(50_000, 250_000), readAll(s, Integer.MAX_VALUE));
        }
        try (HttpSource s = new HttpSource(base + "/plain", Map.of(), 0, -1).chunk(100_000)) {
            assertArrayEquals(DATA, readAll(s, Integer.MAX_VALUE), "a server without ranges sends everything");
        }
    }

    @Test
    void subRangeIsAStreamOfItsOwn() throws Exception {
        try (HttpSource s = new HttpSource(base + "/ranged", Map.of(), 300_000, 300_000 + 4096)) {
            assertEquals(4096, s.size());
            assertArrayEquals(slice(300_000, 4096), readAll(s, Integer.MAX_VALUE));
            s.seek(100);
            assertArrayEquals(slice(300_100, 16), readAll(s, 16));
        }
    }

    @Test
    void serverWithoutRangesStillServesPositions() throws Exception {
        try (HttpSource s = new HttpSource(base + "/plain", Map.of(), 0, -1)) {
            s.seek(700_000);
            assertArrayEquals(slice(700_000, 1000), readAll(s, 1000));
            assertEquals(DATA.length, s.size());
        }
    }

    @Test
    void brokenBodyIsResumedAtThePosition() throws Exception {
        try (HttpSource s = new HttpSource(base + "/ranged", Map.of(), 0, -1)) {
            breakNext.set(1);
            assertArrayEquals(DATA, readAll(s, Integer.MAX_VALUE));
        }
    }

    @Test
    void errorStatusFailsAtConnect() {
        HttpSource s = new HttpSource(base + "/missing", Map.of(), 0, -1);
        Http.StatusException e = assertThrows(Http.StatusException.class, s::connect);
        assertEquals(403, e.status());
        assertEquals(403, s.lastStatus());
        s.close();
    }

    @Test
    void closeFromAnotherThreadEndsABlockedRead() throws Exception {
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/slow", ex -> {
            ex.sendResponseHeaders(200, 1000);
            OutputStream o = ex.getResponseBody();
            o.write(new byte[10]);
            o.flush();
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException ignored) {
                // test over
            }
            ex.close();
        });
        slow.start();
        try {
            HttpSource s = new HttpSource("http://127.0.0.1:" + slow.getAddress().getPort() + "/slow", Map.of(), 0,
                    -1);
            byte[] b = new byte[100];
            assertTrue(s.read(b, 0, 100) > 0);
            Thread closer = new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ignored) {
                    // no-op
                }
                s.close();
            });
            closer.start();
            long t0 = System.nanoTime();
            assertThrows(Exception.class, () -> {
                while (true) {
                    if (s.read(b, 0, 100) < 0) {
                        break;
                    }
                }
            });
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000, "close did not end the read");
            Thread.interrupted();
        } finally {
            slow.stop(0);
        }
    }
}
