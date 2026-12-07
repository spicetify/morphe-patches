package app.spicetify.extension.spotify.extensions;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class JsManifestTest {
    /** The smallest manifest that passes. */
    static JSONObject manifest() throws Exception {
        return new JSONObject().put("api", 1).put("name", "Skip short").put("description", "Skips short songs.")
                .put("version", "1.0.0").put("script", "main.js");
    }

    static JsManifest parse(JSONObject manifest) throws Exception {
        return JsManifest.parse(manifest.toString().getBytes(UTF_8));
    }

    @Test
    public void readsEveryField() throws Exception {
        JsManifest read = parse(manifest()
                .put("permissions", new JSONArray().put("player.read").put("player.control").put("library.read"))
                .put("hosts", new JSONArray().put("example.com").put("*.api.example.org"))
                .put("menus", new JSONArray().put(new JSONObject().put("id", "keep")
                        .put("on", new JSONArray().put("track").put("playlist")).put("title", "Never skip this")))
                .put("settings", new JSONArray()
                        .put(new JSONObject().put("id", "shortest").put("type", "text").put("title", "Shortest")
                                .put("default", "60"))
                        .put(new JSONObject().put("id", "on").put("type", "toggle").put("title", "On")
                                .put("description", "Whether").put("default", true))
                        .put(new JSONObject().put("id", "go").put("type", "button").put("title", "Go")))
                .put("somethingNew", "ignored"));

        assertEquals("Skip short", read.name);
        assertEquals("main.js", read.script);
        assertEquals(new LinkedHashSet<>(Arrays.asList("player.read", "player.control", "library.read")),
                read.permissions);
        assertEquals(Arrays.asList("example.com", "*.api.example.org"), read.hosts);
        assertEquals("keep", read.menus.get(0).id);
        assertTrue(read.menus.get(0).on.contains("playlist"));
        assertEquals("60", read.settings.get(0).fallback);
        assertEquals(Boolean.TRUE, read.settings.get(1).fallback);
        assertEquals("Whether", read.settings.get(1).description);
        assertNull(read.settings.get(2).fallback);
    }

    @Test
    public void optionalFieldsMayBeAbsentOrNullAndABomIsFine() throws Exception {
        JsManifest read = JsManifest.parse(("\ufeff" + manifest().put("permissions", JSONObject.NULL)
                .put("hosts", JSONObject.NULL).put("menus", JSONObject.NULL)).getBytes(UTF_8));

        assertTrue(read.permissions.isEmpty());
        assertTrue(read.hosts.isEmpty());
        assertTrue(read.menus.isEmpty());
        assertTrue(read.settings.isEmpty());
    }

    @Test
    public void requiredStringsAreNotBlankAndWithinTheirLimits() throws Exception {
        String[] keys = {"name", "description", "version"};
        int[] limits = {50, 300, 20};
        for (int i = 0; i < keys.length; i++) {
            parse(manifest().put(keys[i], "x".repeat(limits[i])));
            refused(manifest().put(keys[i], "x".repeat(limits[i] + 1)), keys[i]);
            refused(manifest().put(keys[i], " \u00a0\u2003\u3000"), keys[i]);
            refused(manifest().put(keys[i], 5), keys[i]);
            JSONObject missing = manifest();
            missing.remove(keys[i]);
            refused(missing, keys[i]);
        }
    }

    /** As check-registry.py counts them: an emoji is two. */
    @Test
    public void lengthsAreUtf16UnitsAsStringLengthCounts() throws Exception {
        parse(manifest().put("name", "😀".repeat(25)));
        refused(manifest().put("name", "😀".repeat(26)), "name");
    }

    @Test
    public void namesCantCarryControlOrDirectionCharacters() throws Exception {
        assertEquals("Spotify  Update", parse(manifest().put("name", "Spotify\u202e\nUpdate")).name);
        refused(manifest().put("name", "\u202e\u2066"), "name");
    }

    @Test
    public void apiMustBeTheIntegerOne() throws Exception {
        for (Object api : new Object[] {0, -1, "1", true, JSONObject.NULL}) {
            refused(manifest().put("api", api), "api");
        }
        // org.json writes 1.0 as 1, so a decimal has to be spelled out.
        assertTrue(refusal(manifest().toString().replace("\"api\":1", "\"api\":1.0")).getMessage().contains("api"));
        assertTrue(refusal(manifest().put("api", 2).toString()).newer);
    }

    @Test
    public void anUnknownPermissionNeedsANewerSpicetify() throws Exception {
        JsManifest.Refused refused = refusal(manifest().put("permissions", new JSONArray().put("playlist.write")).toString());
        assertTrue(refused.newer);
        assertEquals("Needs a newer Spicetify", refused.getMessage());
        assertTrue(refusal(manifest().put("permissions", new JSONArray().put(7)).toString()).newer);
    }

    @Test
    public void theScriptPathCantLeaveTheFolder() throws Exception {
        for (String path : new String[] {"", "/main.js", "../main.js", "a/../../main.js", "a..js", "main.js?x",
                "main%2ejs", "ma in.js", "main.js#x", "a\\b.js", "é.js"}) {
            refused(manifest().put("script", path), "script");
        }
        parse(manifest().put("script", "dist/./main.min-2_a.js"));
    }

    @Test
    public void hostsAreNamesOfTwoLabelsOrMoreAndNeverLocalAddressesOrSpotify() throws Exception {
        for (String host : new String[] {"example", "*.com", "localhost", "a.localhost", "printer.local",
                "x.internal", "router.lan", "a.home.arpa", "home.arpa", "127.0.0.1", "10.0.0.1", "0x7f.1", "[::1]",
                "example.com:443", "EXAMPLE.com", "exa_mple.com", "-a.com", "a-.com", "a..com", "example.com.",
                "**.example.com", "spotify.com", "api.spotify.com", "*.spotify.com", "spotify.net", "spoti.fi",
                "i.scdn.co", "spotifycdn.com", "spotify.link", "x.spotify.link", "spotify.app.link",
                "spotify-alternate.app.link", "spotify.test-app.link", "x.spotify-alternate.test-app.link",
                "https://example.com", "example.com/x", "a".repeat(250) + ".com"}) {
            assertFalse(host, JsManifest.isHost(host));
        }
        for (String host : new String[] {"example.com", "*.example.com", "a.b.c.example.org", "xn--bcher-kva.example",
                "spotify.company", "notspotify.com"}) {
            assertTrue(host, JsManifest.isHost(host));
        }
        refused(manifest().put("hosts", new JSONArray().put("localhost")), "host");
        JSONArray nine = new JSONArray();
        for (int i = 0; i < 9; i++) nine.put("h" + i + ".com");
        refused(manifest().put("hosts", nine), "hosts");
    }

    @Test
    public void menusAreFourAtMostWithAnIdKindsAndATitle() throws Exception {
        JSONObject menu = new JSONObject().put("id", "m").put("on", new JSONArray().put("track")).put("title", "T");
        parse(manifest().put("menus", new JSONArray().put(menu).put(menu).put(menu).put(menu)));
        refused(manifest().put("menus", new JSONArray().put(menu).put(menu).put(menu).put(menu).put(menu)), "menus");
        refused(manifest().put("menus", new JSONArray().put(copy(menu).put("id", "A"))), "id");
        refused(manifest().put("menus", new JSONArray().put(copy(menu).put("on", new JSONArray()))), "on");
        refused(manifest().put("menus", new JSONArray().put(copy(menu).put("on", new JSONArray().put("show")))), "on");
        refused(manifest().put("menus", new JSONArray().put(copy(menu).put("title", "x".repeat(41)))), "title");
        refused(manifest().put("menus", new JSONArray().put(7)), "id");
        refused(manifest().put("menus", "track"), "menus");
    }

    @Test
    public void settingsAreTwentyAtMostAndTheirDefaultsFitTheirType() throws Exception {
        JSONObject text = new JSONObject().put("id", "s").put("type", "text").put("title", "S");
        JSONArray twentyOne = new JSONArray();
        for (int i = 0; i < 21; i++) twentyOne.put(copy(text).put("id", "s" + i));
        refused(manifest().put("settings", twentyOne), "settings");
        refused(manifest().put("settings", new JSONArray().put(copy(text).put("id", "a".repeat(33)))), "id");
        refused(manifest().put("settings", new JSONArray().put(copy(text).put("type", "password"))), "type");
        refused(manifest().put("settings", new JSONArray().put(copy(text).put("title", "x".repeat(61)))), "title");
        refused(manifest().put("settings", new JSONArray().put(copy(text).put("description", "x".repeat(201)))),
                "description");
        refused(manifest().put("settings", new JSONArray().put(copy(text).put("default", "x".repeat(2001)))),
                "default");
        refused(manifest().put("settings", new JSONArray().put(copy(text).put("default", 60))), "default");
        refused(manifest().put("settings", new JSONArray().put(copy(text).put("type", "toggle").put("default", "on"))),
                "default");
        JsManifest read = parse(manifest().put("settings", new JSONArray()
                .put(copy(text).put("type", "toggle")).put(copy(text).put("type", "text"))));
        assertEquals("a repeated id counts once", 1, read.settings.size());
        assertEquals(Boolean.FALSE, read.settings.get(0).fallback);
    }

    @Test
    public void onlyOneStrictJsonObjectUnder16KiBIsRead() throws Exception {
        refusal("[]");
        refusal(manifest() + " x");
        refusal("");
        refusal("{\"api\":" + "[".repeat(10_000) + "}");
        refusal("{\"a\":".repeat(5_000) + "1" + "}".repeat(5_000));
        refusal(manifest().put("padding", "x".repeat(16 * 1024)).toString());
        try {
            JsManifest.parse(new byte[] {'{', (byte) 0xff, '}'});
            fail("not UTF-8");
        } catch (JsManifest.Refused expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("UTF-8"));
        }
    }

    @Test
    public void theRegistryKeepsValidEntriesAndDropsTheRest() throws Exception {
        JSONObject good = new JSONObject().put("id", "skip-short").put("repo", "someone/skip-short")
                .put("repoId", 1).put("branch", "main");
        JSONObject folder = copy(good).put("id", "weighted").put("dir", "android/weighted").put("branch", "dev/v2");
        JSONArray entries = new JSONArray().put(good).put(folder)
                .put(copy(good).put("id", "ab"))
                .put(copy(good).put("id", "Skip"))
                .put(copy(good).put("id", "test"))
                .put(copy(good).put("id", "bad-repo").put("repo", "someone"))
                .put(copy(good).put("id", "dots-repo").put("repo", "../x"))
                .put(copy(good).put("id", "bad-branch").put("branch", "a/../b"))
                .put(copy(good).put("id", "null-dir").put("dir", JSONObject.NULL))
                .put(copy(good).put("id", "bad-dir").put("dir", "/abs"))
                .put(copy(good).put("id", "twice"))
                .put(copy(good).put("id", "twice").put("repo", "other/repo"))
                .put("not an object");

        Map<String, JsManifest.Source> found = registry(new JSONObject().put("version", 1).put("extensions", entries));

        assertEquals(Arrays.asList("skip-short", "weighted"), new java.util.ArrayList<>(found.keySet()));
        assertEquals("https://raw.githubusercontent.com/someone/skip-short/refs/heads/main/spicetify-android.json",
                found.get("skip-short").url("spicetify-android.json"));
        assertEquals("https://raw.githubusercontent.com/someone/skip-short/refs/heads/dev/v2/android/weighted/main.js",
                found.get("weighted").url("main.js"));
        assertEquals("someone", found.get("weighted").owner());
    }

    @Test
    public void onlyAVersionOneRegistryUnderItsCapsIsRead() throws Exception {
        JSONArray many = new JSONArray();
        for (int i = 0; i < 501; i++) many.put(new JSONObject());
        for (String text : new String[] {"[]", "{}", "{\"version\":2,\"extensions\":[]}",
                "{\"version\":\"1\",\"extensions\":[]}", "{\"version\":4294967297,\"extensions\":[]}",
                "{\"version\":1}", "{\"version\":1,\"extensions\":{}}",
                new JSONObject().put("version", 1).put("extensions", many).toString(),
                "{\"version\":1,\"extensions\":[],\"x\":\"" + "x".repeat(256 * 1024) + "\"}"}) {
            try {
                JsManifest.registry(text.getBytes(UTF_8));
                fail(text.length() > 80 ? text.substring(0, 80) : text);
            } catch (JsManifest.Refused expected) {
                assertNotNull(expected.getMessage());
            }
        }
        assertTrue(registry(new JSONObject().put("version", 1).put("extensions", new JSONArray())).isEmpty());
    }

    @Test
    public void anAuthorCanTypeARepositoryWithAFolderAndABranch() {
        JsManifest.Source plain = JsManifest.unlisted(" someone/tools ");
        assertEquals("test", plain.id);
        assertEquals("https://raw.githubusercontent.com/someone/tools/refs/heads/main/a.js", plain.url("a.js"));
        assertEquals("https://raw.githubusercontent.com/someone/tools/refs/heads/dev/x/y/a.js",
                JsManifest.unlisted("someone/tools/x/y@dev").url("a.js"));
        assertEquals("https://github.com/someone/tools/tree/refs/heads/dev/x/y",
                JsManifest.unlisted("someone/tools/x/y@dev").page());
        for (String typed : new String[] {"", "tools", "https://github.com/a/b", "a/b@../c", "a/b/..", "a/..", "a/b@"}) {
            assertNull(typed, JsManifest.unlisted(typed));
        }
    }

    @Test
    public void aGrantCoversWhatItNamesAndWildcardsCoverNamesBelowThemOnly() throws Exception {
        JsManifest.Grant grant = JsManifest.Grant.of(parse(manifest()
                .put("permissions", new JSONArray().put("player.read"))
                .put("hosts", new JSONArray().put("*.example.com").put("other.org"))));

        assertTrue(grant.covers(parse(manifest())));
        assertTrue(grant.covers(asking("player.read", "a.example.com", "*.b.example.com", "*.example.com", "other.org")));
        assertFalse(grant.covers(asking("player.control")));
        assertFalse(grant.covers(asking("player.read", "example.com")));
        assertFalse(grant.covers(asking("player.read", "badexample.com")));
        assertFalse(grant.covers(asking("player.read", "*.other.org")));
        assertFalse(grant.covers(asking("player.read", "a.other.org")));
        assertTrue(JsManifest.covers(Collections.singletonList("*.a.com"), "x.y.a.com"));
    }

    @Test
    public void aSavedGrantNeverWidens() throws Exception {
        JsManifest.Grant grant = JsManifest.Grant.fromJson(new JSONObject()
                .put("permissions", new JSONArray().put("player.read").put("root"))
                .put("hosts", new JSONArray().put("a.com").put("localhost").put("127.0.0.1")));

        assertEquals(Collections.singleton("player.read"), grant.permissions);
        assertEquals(Collections.singletonList("a.com"), grant.hosts);
        JSONObject saved = grant.toJson();
        assertEquals(grant.permissions, JsManifest.Grant.fromJson(saved).permissions);
    }

    private static JsManifest asking(String permission, String... hosts) throws Exception {
        return parse(manifest().put("permissions", new JSONArray().put(permission))
                .put("hosts", new JSONArray(Arrays.asList(hosts))));
    }

    private static Map<String, JsManifest.Source> registry(JSONObject registry) throws Exception {
        return JsManifest.registry(registry.toString().getBytes(UTF_8));
    }

    private static JSONObject copy(JSONObject object) throws Exception {
        return new JSONObject(object.toString());
    }

    private static void refused(JSONObject manifest, String about) throws Exception {
        JsManifest.Refused refused = refusal(manifest.toString());
        assertTrue(refused.getMessage(), refused.getMessage().contains(about));
    }

    private static JsManifest.Refused refusal(String text) {
        try {
            JsManifest.parse(text.getBytes(UTF_8));
        } catch (JsManifest.Refused expected) {
            return expected;
        }
        throw new AssertionError("accepted " + (text.length() > 200 ? text.substring(0, 200) : text));
    }
}
