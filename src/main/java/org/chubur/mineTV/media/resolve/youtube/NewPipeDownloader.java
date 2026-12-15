package org.chubur.mineTV.media.resolve.youtube;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.chubur.mineTV.media.resolve.Http;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;

/** NewPipeExtractor's {@link Downloader} on the shared JDK {@link java.net.http.HttpClient} (MOD_PROMPT §3). */
final class NewPipeDownloader extends Downloader {

    /** Headers the JDK client sets itself and refuses from callers; Accept-Encoding: we read plain bodies. */
    private static final Set<String> SKIPPED = Set.of("host", "connection", "content-length", "expect", "upgrade",
            "accept-encoding");

    @Override
    public Response execute(Request request) throws IOException, ReCaptchaException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(request.url())).timeout(Duration.ofSeconds(20));
        boolean ua = false;
        for (Map.Entry<String, List<String>> h : request.headers().entrySet()) {
            String name = h.getKey().toLowerCase(Locale.ROOT);
            if (SKIPPED.contains(name)) {
                continue;
            }
            ua |= name.equals("user-agent");
            for (String v : h.getValue()) {
                b.header(h.getKey(), v);
            }
        }
        if (!ua) {
            b.header("User-Agent", Http.USER_AGENT);
        }
        byte[] data = request.dataToSend();
        switch (request.httpMethod()) {
            case "GET" -> b.GET();
            case "HEAD" -> b.method("HEAD", HttpRequest.BodyPublishers.noBody());
            case "POST" -> b.POST(data == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(data));
            default -> b.method(request.httpMethod(), data == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(data));
        }
        HttpResponse<byte[]> r;
        try {
            r = Http.client().send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        if (r.statusCode() == 429) {
            throw new ReCaptchaException("reCaptcha challenge requested (HTTP 429)", request.url());
        }
        String body = r.body() == null ? "" : new String(r.body(), StandardCharsets.UTF_8);
        return new Response(r.statusCode(), "", r.headers().map(), body, r.uri().toString());
    }
}
