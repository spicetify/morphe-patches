package app.spicetify.extension.spotify.extensions;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.PasswordAuthentication;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class JsFetchTest {
    private static final List<String> HOSTS = Arrays.asList("api.example.com", "*.cdn.example.com");

    /** Each URL's answer; every connection opened is kept. */
    private final Map<String, Fake> answers = new HashMap<>();
    private final List<Fake> opened = new ArrayList<>();
    private final CookieHandler cookies = CookieHandler.getDefault();
    private final JsFetch.Opener opener = JsFetch.opener;
    private final JsFetch.Resolver resolver = JsFetch.resolver;
    /** Each name's addresses; any other name has a public one. */
    private final Map<String, String[]> names = new HashMap<>();

    @Before
    public void fakeTheNetwork() {
        CookieHandler.setDefault(null);
        JsFetch.resolver = host -> {
            String[] found = names.getOrDefault(host, new String[] {"93.184.215.14"});
            InetAddress[] addresses = new InetAddress[found.length];
            for (int i = 0; i < found.length; i++) addresses[i] = InetAddress.getByName(found[i]);
            return addresses;
        };
        JsFetch.opener = url -> {
            Fake answer = answers.get(url.toString());
            // Recorded even without an answer, so "nothing was opened" means no request was tried.
            Fake connection = answer == null ? new Fake(url) : answer.on(url);
            opened.add(connection);
            if (answer == null) throw new IOException("unexpected " + url);
            return connection;
        };
    }

    @After
    public void restore() {
        JsFetch.opener = opener;
        JsFetch.resolver = resolver;
        CookieHandler.setDefault(cookies);
        Authenticator.setDefault(null);
    }

    @Test
    public void getsAGrantedHostAndSendsOnlyItsUserAgent() throws Exception {
        answer("https://api.example.com/v1?q=a%20b", 200, "{\"a\":1}");

        JsFetch.Response response = JsFetch.get("https://API.example.com:443/v1?q=a%20b#frag", HOSTS);

        assertEquals(200, response.status);
        assertEquals("{\"a\":1}", response.text);
        Fake sent = opened.get(0);
        assertEquals(Map.of("User-Agent", "spicetify-android-patches"), sent.headers);
        assertFalse("redirects are followed by hand", sent.getInstanceFollowRedirects());
        assertFalse(sent.getUseCaches());
        assertTrue(sent.disconnected);
    }

    @Test
    public void anyStatusAnswers() throws Exception {
        answer("https://x.cdn.example.com/gone", 404, "not here");
        answer("https://api.example.com/boom", 500, "");

        assertEquals("not here", JsFetch.get("https://x.cdn.example.com/gone", HOSTS).text);
        assertEquals(500, JsFetch.get("https://api.example.com/boom", HOSTS).status);
    }

    @Test
    public void refusesEverythingElseBeforeConnecting() {
        for (String url : new String[] {"http://api.example.com/", "https://evil.com/", "https://cdn.example.com/",
                "https://api.example.com.evil.com/", "https://api.example.com@evil.com/",
                "https://user@api.example.com/", "https://api.example.com:8443/", "https://api.example.com./",
                "https://127.0.0.1/", "https://[::1]/", "https://localhost/", "https://spotify.com/",
                "https://api_x.cdn.example.com/", "file:///etc/hosts", "content://x", "data:text/plain,x",
                "//api.example.com/x", "api.example.com", "https://api.example.com\\@evil.com/", "https:// api"}) {
            refused(url, HOSTS);
        }
        refused("https://api.example.com/", List.of());
        assertTrue("nothing was opened", opened.isEmpty());
    }

    @Test
    public void followsUpToThreeRedirectsCheckingEachHop() throws Exception {
        redirect("https://api.example.com/1", 301, "/2");
        redirect("https://api.example.com/2", 302, "https://a.cdn.example.com/3");
        redirect("https://a.cdn.example.com/3", 307, "4");
        answer("https://a.cdn.example.com/4", 200, "there");

        assertEquals("there", JsFetch.get("https://api.example.com/1", HOSTS).text);
        assertEquals(4, opened.size());

        redirect("https://a.cdn.example.com/4", 308, "/5");
        refused("https://api.example.com/1", HOSTS, "Too many redirects");
    }

    @Test
    public void aRedirectOffTheGrantOrOffHttpsIsRefused() {
        redirect("https://api.example.com/out", 302, "https://evil.com/steal");
        redirect("https://api.example.com/down", 302, "http://api.example.com/x");
        redirect("https://api.example.com/protocol-relative", 302, "//evil.com/x");
        redirect("https://api.example.com/junk", 302, "http://[");

        refused("https://api.example.com/out", HOSTS, "evil.com");
        refused("https://api.example.com/down", HOSTS, "https");
        refused("https://api.example.com/protocol-relative", HOSTS, "evil.com");
        refused("https://api.example.com/junk", HOSTS, "URL");
        assertEquals("only the first hop of each", 4, opened.size());
    }

    @Test
    public void anAnswerOverFourMiBIsRefused() {
        Fake declared = answer("https://api.example.com/declared", 200, "");
        declared.length = JsFetch.MAX_BYTES + 1L;
        answer("https://api.example.com/streamed", 200, "x".repeat(JsFetch.MAX_BYTES + 1));

        refused("https://api.example.com/declared", HOSTS, "4 MiB");
        refused("https://api.example.com/streamed", HOSTS, "4 MiB");
    }

    @Test
    public void aBinaryAnswerIsRefused() throws Exception {
        answer("https://api.example.com/zeros", 200, "\0".repeat(64 * 1024 + 1));
        answer("https://api.example.com/lines", 200, "a\n\r\t".repeat(100_000));

        refused("https://api.example.com/zeros", HOSTS, "isn't text");
        assertEquals(400_000, JsFetch.get("https://api.example.com/lines", HOSTS).text.length());
    }

    @Test
    public void onlyItsOwnRefusalsAreRefused() {
        answers.put("https://api.example.com/", null); // the fake throws as the network would
        try {
            JsFetch.get("https://api.example.com/", HOSTS);
            fail();
        } catch (IOException expected) {
            assertFalse("a network failure's words stay out of scripts", expected instanceof JsFetch.Refused);
        }
        try {
            JsFetch.get("https://evil.com/", HOSTS);
            fail();
        } catch (IOException expected) {
            assertTrue(expected instanceof JsFetch.Refused);
        }
    }

    @Test
    public void aUrlSpotifyHasCookiesForIsNotRequested() throws Exception {
        CookieManager jar = new CookieManager();
        HttpCookie cookie = new HttpCookie("session", "secret");
        cookie.setDomain("api.example.com");
        cookie.setPath("/");
        cookie.setVersion(0);
        jar.getCookieStore().add(URI.create("https://api.example.com/"), cookie);
        CookieHandler.setDefault(jar);
        answer("https://x.cdn.example.com/", 200, "fine");

        refused("https://api.example.com/", HOSTS, "cookies");
        assertTrue(opened.isEmpty());
        assertEquals("another host has none", "fine", JsFetch.get("https://x.cdn.example.com/", HOSTS).text);

        redirect("https://x.cdn.example.com/over", 302, "https://api.example.com/");
        refused("https://x.cdn.example.com/over", HOSTS, "cookies");
    }

    @Test
    public void aUrlSpotifyWouldSignInToIsNotRequested() {
        Authenticator.setDefault(new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication("me", "secret".toCharArray());
            }
        });

        refused("https://api.example.com/", HOSTS, "password");
        assertTrue(opened.isEmpty());
    }

    @Test
    public void aNameThatStandsForAnAddressInThePhonesNetworkIsRefused() throws Exception {
        for (String address : new String[] {"127.0.0.1", "0.0.0.0", "10.0.0.1", "172.16.0.1", "172.31.255.1",
                "192.168.1.1", "169.254.1.1", "100.64.0.1", "100.127.255.1", "::1", "::", "fe80::1", "fec0::1",
                "fc00::1", "fdff::1"}) {
            names.put("api.example.com", new String[] {address});
            refused("https://api.example.com/", HOSTS, "your own network");
        }
        names.put("api.example.com", new String[] {"93.184.215.14", "192.168.1.1"});
        refused("https://api.example.com/", HOSTS, "your own network");
        byte[] mapped = new byte[16]; // ::ffff:192.168.1.1, as a DNS answer can spell it
        mapped[10] = mapped[11] = (byte) 0xff;
        System.arraycopy(InetAddress.getByName("192.168.1.1").getAddress(), 0, mapped, 12, 4);
        InetAddress spelled = Inet6Address.getByAddress(null, mapped, -1);
        JsFetch.resolver = host -> new InetAddress[] {spelled};
        refused("https://api.example.com/", HOSTS, "your own network");
        assertTrue("nothing was opened", opened.isEmpty());
    }

    @Test
    public void publicAddressesPassAndEachHopIsResolved() throws Exception {
        answer("https://api.example.com/", 200, "fine");
        for (String address : new String[] {"93.184.215.14", "172.32.0.1", "100.63.255.1", "100.128.0.1",
                "192.169.0.1", "2606:4700::1111"}) {
            names.put("api.example.com", new String[] {address});
            assertEquals(address, "fine", JsFetch.get("https://api.example.com/", HOSTS).text);
        }
        names.remove("api.example.com");
        redirect("https://api.example.com/in", 302, "https://192-168-1-1.cdn.example.com/");
        names.put("192-168-1-1.cdn.example.com", new String[] {"192.168.1.1"});
        opened.clear();

        refused("https://api.example.com/in", HOSTS, "your own network");

        assertEquals("only the first hop", 1, opened.size());
    }

    private Fake answer(String url, int status, String body) {
        Fake fake = new Fake(null);
        fake.status = status;
        fake.body = body.getBytes(UTF_8);
        answers.put(url, fake);
        return fake;
    }

    private void redirect(String url, int status, String location) {
        answer(url, status, "").location = location;
    }

    private static void refused(String url, List<String> hosts) {
        refused(url, hosts, "");
    }

    private static void refused(String url, List<String> hosts, String why) {
        try {
            JsFetch.get(url, hosts);
            fail(url);
        } catch (IOException expected) {
            assertTrue(url + ": " + expected.getMessage(), expected.getMessage().contains(why));
        }
    }

    private static final class Fake extends HttpURLConnection {
        int status;
        byte[] body;
        String location;
        long length = -1;
        boolean disconnected;
        final Map<String, String> headers = new HashMap<>();

        Fake(URL url) {
            super(url);
        }

        Fake on(URL url) {
            Fake copy = new Fake(url);
            copy.status = status;
            copy.body = body;
            copy.location = location;
            copy.length = length;
            return copy;
        }

        @Override public void setRequestProperty(String name, String value) {
            headers.put(name, value);
        }

        @Override public int getResponseCode() {
            return status;
        }

        @Override public String getHeaderField(String name) {
            return "Location".equals(name) ? location : null;
        }

        @Override public long getContentLengthLong() {
            return length;
        }

        @Override public InputStream getInputStream() throws IOException {
            if (status >= 400) throw new IOException("HTTP " + status);
            return new ByteArrayInputStream(body);
        }

        @Override public InputStream getErrorStream() {
            return status >= 400 && body.length > 0 ? new ByteArrayInputStream(body) : null;
        }

        @Override public void connect() {}

        @Override public void disconnect() {
            disconnected = true;
        }

        @Override public boolean usingProxy() {
            return false;
        }
    }
}
