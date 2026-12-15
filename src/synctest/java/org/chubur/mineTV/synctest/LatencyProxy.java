package org.chubur.mineTV.synctest;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * TCP proxy that delays every chunk in each direction by {@code delay ± jitter} (uniform). TCP keeps byte
 * order, so a chunk is never delivered before the previous one of the same direction: with jitter, bursts
 * queue behind the slowest chunk (head-of-line blocking), as on a real congested link.
 */
final class LatencyProxy implements AutoCloseable {

    private record Chunk(long dueNanos, byte[] data) { }

    private static final Chunk EOF = new Chunk(0, new byte[0]);

    private final ServerSocket listener;
    private final InetSocketAddress target;
    private final long delayNanos;
    private final long jitterNanos;
    private final AtomicLong chunks = new AtomicLong();
    private final AtomicLong delaySumNanos = new AtomicLong();
    private final AtomicLong delayMaxNanos = new AtomicLong();
    private volatile boolean closed;

    /**
     * @param listenPort local port the client connects to
     * @param target     the real server
     * @param delayMs    one-way delay per direction
     * @param jitterMs   uniform jitter ± per chunk
     */
    LatencyProxy(int listenPort, InetSocketAddress target, long delayMs, long jitterMs) throws IOException {
        this.listener = new ServerSocket();
        this.listener.setReuseAddress(true);
        this.listener.bind(new InetSocketAddress("127.0.0.1", listenPort));
        this.target = target;
        this.delayNanos = delayMs * 1_000_000L;
        this.jitterNanos = jitterMs * 1_000_000L;
        Thread.ofPlatform().daemon().name("proxy-accept").start(this::acceptLoop);
    }

    int port() {
        return listener.getLocalPort();
    }

    /** @return {chunks, mean delay ms, max delay ms} over both directions, as actually applied */
    double[] stats() {
        long n = chunks.get();
        return new double[] {n, n == 0 ? 0 : delaySumNanos.get() / 1e6 / n, delayMaxNanos.get() / 1e6};
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket client = listener.accept();
                Socket server = new Socket();
                server.connect(target, 5_000);
                client.setTcpNoDelay(true);
                server.setTcpNoDelay(true);
                pipe(client, server, "c2s");
                pipe(server, client, "s2c");
            } catch (IOException e) {
                if (!closed) {
                    System.err.println("[proxy] " + e);
                }
            }
        }
    }

    private void pipe(Socket from, Socket to, String name) {
        BlockingQueue<Chunk> queue = new LinkedBlockingQueue<>();
        Thread.ofPlatform().daemon().name("proxy-read-" + name).start(() -> {
            long lastDue = 0;
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = from.getInputStream()) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    long now = System.nanoTime();
                    long jitter = jitterNanos == 0 ? 0
                            : ThreadLocalRandom.current().nextLong(-jitterNanos, jitterNanos + 1);
                    long due = Math.max(lastDue, now + delayNanos + jitter);
                    lastDue = due;
                    queue.add(new Chunk(due, Arrays.copyOf(buf, n)));
                    chunks.incrementAndGet();
                    delaySumNanos.addAndGet(due - now);
                    delayMaxNanos.accumulateAndGet(due - now, Math::max);
                }
            } catch (IOException e) {
                // connection closed
            }
            queue.add(EOF);
        });
        Thread.ofPlatform().daemon().name("proxy-write-" + name).start(() -> {
            try (OutputStream out = to.getOutputStream()) {
                while (true) {
                    Chunk c = queue.take();
                    if (c == EOF) {
                        break;
                    }
                    long wait;
                    while ((wait = c.dueNanos() - System.nanoTime()) > 0) {
                        LockSupport.parkNanos(wait);
                    }
                    out.write(c.data());
                    out.flush();
                }
            } catch (IOException | InterruptedException e) {
                // connection closed
            } finally {
                closeQuietly(to);
                closeQuietly(from);
            }
        });
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // already closed
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        listener.close();
    }
}
