package org.chubur.mineTV.media.resolve;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Shared HTTP client of the resolvers (MOD_PROMPT §3): browser-like user agent, redirects, timeouts.
 * Callers run on resolver/feed threads, never on the render thread.
 */
public final class Http {

    /** Same browser user agent as the FFmpeg inputs. */
    public static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0 Safari/537.36";

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private Http() {
    }

    /** A non-2xx response. */
    public static final class StatusException extends IOException {
        private final int status;

        public StatusException(int status, String url) {
            super("HTTP " + status + " for " + shorten(url));
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    public static HttpClient client() {
        return CLIENT;
    }

    /** GET as text (UTF-8). */
    public static String getText(String url, Map<String, String> headers) throws IOException, InterruptedException {
        HttpResponse<String> r = CLIENT.send(request(url, headers).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        check(r.statusCode(), url);
        return r.body();
    }

    /** POST JSON, response as text. */
    public static String postJson(String url, String json, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpResponse<String> r = CLIENT.send(request(url, headers).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        check(r.statusCode(), url);
        return r.body();
    }

    /** GET as a stream (caller closes); optional byte range {@code {length, offset}}. */
    public static InputStream getStream(String url, Map<String, String> headers, long[] range)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = request(url, headers).GET();
        if (range != null) {
            b.header("Range", "bytes=" + range[1] + "-" + (range[1] + range[0] - 1));
        }
        HttpResponse<InputStream> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        if (r.statusCode() / 100 != 2) {
            r.body().close();
            throw new StatusException(r.statusCode(), url);
        }
        return r.body();
    }

    public static HttpRequest.Builder request(String url, Map<String, String> headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                .header("User-Agent", USER_AGENT);
        if (headers != null) {
            headers.forEach(b::setHeader);
        }
        return b;
    }

    private static void check(int status, String url) throws StatusException {
        if (status / 100 != 2) {
            throw new StatusException(status, url);
        }
    }

    /**
     * URL for logs: no query string, no path segments between the second and the last, and long segments cut.
     * Signatures and tokens live in queries (googlevideo), in long path segments (Twitch playlist URLs) or as
     * path parameters (YouTube manifests carry {@code /expire/…/ip/<client IP>/…}).
     */
    public static String shorten(String url) {
        int q = url.indexOf('?');
        String base = q < 0 ? url : url.substring(0, q);
        int scheme = base.indexOf("://");
        int pathStart = scheme < 0 ? 0 : base.indexOf('/', scheme + 3);
        if (pathStart < 0) {
            return q < 0 ? base : base + "?…";
        }
        String[] parts = base.substring(pathStart + 1).split("/", -1);
        StringBuilder b = new StringBuilder(base.substring(0, pathStart));
        for (int i = 0; i < parts.length; i++) {
            if (parts.length > 3 && i >= 2 && i < parts.length - 1) {
                if (i == 2) {
                    b.append("/…");
                }
                continue;
            }
            String part = parts[i];
            b.append('/').append(part.length() > 48 ? part.substring(0, 12) + "…" : part);
        }
        return q < 0 ? b.toString() : b + "?…";
    }
}
