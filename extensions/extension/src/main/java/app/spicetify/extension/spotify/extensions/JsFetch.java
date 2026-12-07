package app.spicetify.extension.spotify.extensions;

import app.spicetify.extension.spotify.settings.Marketplace;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * {@code spicetify.fetch}: an https GET to a host the user granted, and nothing else. No cookies and no
 * authorization, a fixed User-Agent, each redirect checked like the first URL, 4 MiB and 60 s at most.
 * Any HTTP status is an answer; a refusal, a network error or a cap throws.
 */
final class JsFetch {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final long DEADLINE_MILLIS = 60_000;

    /** Opens connections; tests replace it with a fake. */
    static Opener opener = url -> (HttpURLConnection) url.openConnection();
    /** Two requests at a time across all extensions; the rest wait their turn. */
    static final ThreadPoolExecutor POOL = pool();

    interface Opener {
        HttpURLConnection open(URL url) throws IOException;
    }

    static final class Response {
        final int status;
        /** The body as UTF-8 text; null for a redirect still to follow. */
        final String text;
        private final String location;

        private Response(int status, String text, String location) {
            this.status = status;
            this.text = text;
            this.location = location;
        }
    }

    private JsFetch() {}

    /** GETs {@code url} from one of {@code hosts}. Blocks, so only {@link #POOL}'s threads call it. */
    static Response get(String url, Collection<String> hosts) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MILLIS);
        URI uri = allowed(url, hosts);
        for (int redirects = 0; ; redirects++) {
            refuseCredentials(uri);
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) throw new IOException("Too slow: " + uri.getHost());
            HttpURLConnection connection = opener.open(uri.toURL());
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            URI from = uri;
            Response answer = Marketplace.guarded(connection, left, open -> read(open, from, deadline));
            if (answer.location == null) return answer;
            if (redirects == MAX_REDIRECTS) throw new IOException("Too many redirects");
            uri = allowed(answer.location, hosts);
        }
    }

    private static Response read(HttpURLConnection connection, URI uri, long deadline) throws IOException {
        int status = connection.getResponseCode();
        String location = connection.getHeaderField("Location");
        if (location != null && (status == 301 || status == 302 || status == 303 || status == 307 || status == 308)) {
            try {
                return new Response(status, null, uri.resolve(location).toString());
            } catch (IllegalArgumentException e) {
                throw new IOException("A redirect from " + uri.getHost() + " isn't a URL");
            }
        }
        if (connection.getContentLengthLong() > MAX_BYTES) throw new IOException("The answer is over 4 MiB");
        try (InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
            byte[] body = input == null ? new byte[0]
                    : Marketplace.readCapped(input, MAX_BYTES, deadline, uri.toString());
            return new Response(status, new String(body, StandardCharsets.UTF_8), null);
        }
    }

    /**
     * {@code url} as it will be requested, or why not: https on port 443, no user info and a granted host.
     * It's rebuilt from its checked parts, so the connection can't read it any other way.
     */
    static URI allowed(String url, Collection<String> hosts) throws IOException {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new IOException("That isn't a URL");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            throw new IOException("Only https URLs are allowed");
        }
        if (uri.getRawUserInfo() != null) throw new IOException("A URL can't carry a user name");
        if (uri.getPort() != -1 && uri.getPort() != 443) throw new IOException("Only port 443 is allowed");
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (!JsManifest.isName(host) || !JsManifest.covers(hosts, host)) {
            throw new IOException(host + " isn't one of its hosts");
        }
        String query = uri.getRawQuery();
        return URI.create("https://" + host + uri.getRawPath() + (query == null ? "" : "?" + query));
    }

    /**
     * HttpURLConnection adds the default {@link CookieHandler}'s cookies, and answers a 401 with the default
     * {@link Authenticator}, by itself. So when either has something for this URL, the request isn't made.
     */
    private static void refuseCredentials(URI uri) throws IOException {
        CookieHandler cookies = CookieHandler.getDefault();
        if (cookies != null) {
            for (List<String> values : cookies.get(uri, new HashMap<>()).values()) {
                if (!values.isEmpty()) {
                    throw new IOException("Spotify has cookies for " + uri.getHost() + ", so it isn't fetched");
                }
            }
        }
        if (Authenticator.requestPasswordAuthentication(uri.getHost(), null, 443, "https", null, "basic") != null) {
            throw new IOException("Spotify has a password for " + uri.getHost() + ", so it isn't fetched");
        }
    }

    private static ThreadPoolExecutor pool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "Spicetify JS fetch");
            thread.setDaemon(true);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
}
