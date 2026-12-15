package org.chubur.mineTV.server.source;

import java.net.URI;
import java.util.Locale;
import org.chubur.mineTV.protocol.Protocol;

/** URL validation of PROTOCOL.md §9: max 2048 chars, scheme {@code http} or {@code https}, a host. */
public final class UrlValidator {

    private UrlValidator() {
    }

    /** @return whether the URL is acceptable */
    public static boolean isValid(String url) {
        if (url == null || url.isEmpty() || url.length() > Protocol.MAX_URL) {
            return false;
        }
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return false;
            }
            scheme = scheme.toLowerCase(Locale.ROOT);
            return (scheme.equals("http") || scheme.equals("https")) && uri.getHost() != null
                    && !uri.getHost().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }
}
