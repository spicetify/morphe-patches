package app.spicetify.extension.spotify.extensions;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class JsInstallsTest {
    private static final String REGISTRY = "https://test.invalid/registry.json";
    private static final String ID = "skip-short";

    private final Context context = RuntimeEnvironment.getApplication();
    /** What GitHub serves, by URL; anything else is a 404. */
    private final Map<String, byte[]> files = new HashMap<>();
    private final JsInstalls.Fetcher fetcher = JsInstalls.fetcher;
    private long now = 1_000_000_000L;
    private JsManifest.Source source;

    @Before
    public void serve() throws Exception {
        JsInstalls.fetcher = (url, max) -> {
            byte[] body = files.get(url);
            if (body == null) throw new FileNotFoundException(url);
            if (body.length > max) throw new IOException("Too large");
            return body;
        };
        JsInstalls.registryUrl = REGISTRY;
        JsInstalls.clock = () -> now;
        JsInstalls.forget();
        source = entry(ID, "someone/skip-short");
        publish(source, manifest("1.0.0"), "// v1");
    }

    @After
    public void restore() {
        JsInstalls.fetcher = fetcher;
        JsInstalls.registryUrl = JsInstalls.REGISTRY_URL;
        JsInstalls.clock = System::currentTimeMillis;
        JsInstalls.forget();
    }

    @Test
    public void anInstallKeepsItsGrantAndFilesAcrossARestart() throws Exception {
        install();

        JsInstalls.Installed installed = restart().get(ID);

        assertEquals("1.0.0", installed.manifest.version);
        assertEquals(Collections.singleton("player.read"), installed.grant.permissions);
        assertEquals("someone", installed.source.owner());
        assertEquals("// v1", new String(JsInstalls.of(context).script(ID), UTF_8));
    }

    @Test
    public void anUpdateThatAsksForNothingNewAppliesAtTheNextStart() throws Exception {
        install();
        publish(source, manifest("1.1.0"), "// v2");

        JsInstalls installs = JsInstalls.of(context);
        installs.update(Collections.singletonList(ID));

        assertEquals("the current one runs on", "// v1", new String(installs.script(ID), UTF_8));
        assertFalse(installs.needsApproval(installs.get(ID)));
        JsInstalls.Installed updated = restart().get(ID);
        assertEquals("1.1.0", updated.manifest.version);
        assertEquals("// v2", new String(JsInstalls.of(context).script(ID), UTF_8));
    }

    @Test
    public void anUpdateAskingForMoreWaitsUntilApproved() throws Exception {
        install();
        publish(source, manifest("2.0.0").put("permissions", new JSONArray().put("library.read")), "// v2");
        JsInstalls installs = JsInstalls.of(context);
        installs.update(Collections.singletonList(ID));

        assertTrue(installs.needsApproval(installs.get(ID)));
        assertEquals("2.0.0", installs.pending(installs.get(ID)).version);
        JsInstalls.Installed waiting = restart().get(ID);
        assertEquals("1.0.0", waiting.manifest.version);
        assertEquals(Collections.singleton("player.read"), waiting.grant.permissions);

        JsInstalls reloaded = JsInstalls.of(context);
        reloaded.approve(waiting, reloaded.pending(waiting));
        assertFalse(reloaded.needsApproval(waiting));
        JsInstalls.Installed updated = restart().get(ID);
        assertEquals("2.0.0", updated.manifest.version);
        assertEquals(Collections.singleton("library.read"), updated.grant.permissions);
    }

    @Test
    public void anApprovalDoesntCoverALaterUpdateThatAsksForMore() throws Exception {
        install();
        publish(source, manifest("2.0.0").put("hosts", new JSONArray().put("a.com")), "// v2");
        JsInstalls installs = JsInstalls.of(context);
        installs.update(Collections.singletonList(ID));
        JsManifest shown = installs.pending(installs.get(ID));
        publish(source, manifest("3.0.0").put("hosts", new JSONArray().put("a.com").put("b.com")), "// v3");
        installs.update(Collections.singletonList(ID));

        installs.approve(installs.get(ID), shown); // the sheet showed 2.0.0 while 3.0.0 arrived

        assertTrue(installs.needsApproval(installs.get(ID)));
        assertEquals("1.0.0", restart().get(ID).manifest.version);
    }

    @Test
    public void aFailedOrInvalidDownloadChangesNothing() throws Exception {
        install();
        JsInstalls installs = JsInstalls.of(context);
        files.clear();
        installs.update(Collections.singletonList(ID));
        publish(source, manifest("2.0.0").put("api", 2), "// v2");
        installs.update(Collections.singletonList(ID));
        publish(source, manifest("2.0.0").put("script", "../x.js"), "// v2");
        installs.update(Collections.singletonList(ID));
        publish(source, manifest("2.0.0"), "// v2");
        files.put(source.url("main.js"), new byte[] {(byte) 0xff});
        installs.update(Collections.singletonList(ID));

        assertNull(installs.pending(installs.get(ID)));
        assertEquals("1.0.0", restart().get(ID).manifest.version);
    }

    @Test
    public void anUpdateRevertedOnGitHubIsForgotten() throws Exception {
        install();
        JsInstalls installs = JsInstalls.of(context);
        publish(source, manifest("2.0.0"), "// v2");
        installs.update(Collections.singletonList(ID));
        publish(source, manifest("1.0.0"), "// v1");

        installs.update(Collections.singletonList(ID));

        assertEquals("1.0.0", restart().get(ID).manifest.version);
        assertFalse(new File(context.getFilesDir(), "spicetify_js/" + ID + "/script.js.pending").exists());
    }

    @Test
    public void anEntryGoneFromTheRegistryRevokesTheCodeAndKeepsWhatItStored() throws Exception {
        JsInstalls.Installed installed = install();
        JsInstalls installs = JsInstalls.of(context);
        installs.store(installed, "kept", "value");
        installs.flush(installed);
        list();

        List<JsInstalls.Installed> revoked = installs.checkRegistry();

        assertEquals(1, revoked.size());
        assertNull(installs.get(ID));
        File dir = new File(context.getFilesDir(), "spicetify_js/" + ID);
        assertEquals(Collections.singletonList("data-someone~skip-short.json"), Arrays.asList(dir.list()));
        assertNull(restart().get(ID));
        list(source.toJson());
        JsInstalls.of(context).checkRegistry();
        assertEquals("a reinstall finds it", "value", JsInstalls.of(context).stored(install(), "kept"));
    }

    @Test
    public void anEntryThatMovedIsRevoked() throws Exception {
        for (String[] moved : new String[][] {{"repo", "other/skip-short"}, {"branch", "dev"}, {"dir", "sub"}}) {
            list(source.toJson());
            JsInstalls.of(context).checkRegistry();
            install();
            JSONObject entry = source.toJson().put(moved[0], moved[1]);
            list(entry);

            assertEquals(moved[0], 1, JsInstalls.of(context).checkRegistry().size());
        }
    }

    @Test
    public void aFailedOrUnreadableRegistryRevokesNothingAndKeepsTheCache() throws Exception {
        install();
        list(source.toJson());
        JsInstalls installs = JsInstalls.of(context);
        assertTrue(installs.checkRegistry().isEmpty());
        for (String body : new String[] {null, "not json", "{\"version\":2,\"extensions\":[]}",
                "{\"version\":1,\"extensions\":\"\"}"}) {
            if (body == null) files.remove(REGISTRY);
            else files.put(REGISTRY, body.getBytes(UTF_8));
            try {
                installs.checkRegistry();
                fail(body);
            } catch (IOException expected) {
                assertNotNull(expected);
            }
        }

        assertNotNull(installs.get(ID));
        assertTrue(installs.revokeFromCache().isEmpty());
    }

    @Test
    public void aStartRevokesWhatTheCachedRegistryDoesntList() throws Exception {
        install();
        // As when Spotify died after saving a fetched registry and before removing what it dropped.
        java.nio.file.Files.write(new File(context.getFilesDir(), "spicetify_js/registry.json").toPath(),
                "{\"fetchedAt\":1,\"entries\":[]}".getBytes(UTF_8));

        assertEquals(1, restart().revokeFromCache().size());
        assertNull(JsInstalls.of(context).get(ID));
    }

    @Test
    public void anEntryTheLatestRegistryDroppedCantBeInstalled() throws Exception {
        JsInstalls.Bundle bundle = JsInstalls.download(source); // listed when the row was shown
        list();
        JsInstalls.of(context).checkRegistry();

        try {
            JsInstalls.of(context).install(bundle);
            fail("it's gone from the registry");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("no longer listed"));
        }
        assertNull(JsInstalls.of(context).get(ID));
    }

    @Test
    public void anotherRepositoryUnderAReusedIdDoesntSeeWhatWasStored() throws Exception {
        JsInstalls.Installed first = install();
        JsInstalls installs = JsInstalls.of(context);
        installs.store(first, "secret", "theirs");
        installs.flush(first);
        JsManifest.Source other = entry(ID, "someone-else/skip-short");
        publish(other, manifest("1.0.0"), "//");
        list(other.toJson());
        installs.checkRegistry();

        JsInstalls.Installed second = installs.install(JsInstalls.download(other));

        assertNull(installs.stored(second, "secret"));
        JsManifest.Source renamedCase = entry(ID, "Someone/Skip-Short");
        publish(renamedCase, manifest("1.0.0"), "//");
        list(renamedCase.toJson());
        installs.checkRegistry();
        assertEquals("GitHub's names don't differ by case", "theirs",
                installs.stored(installs.install(JsInstalls.download(renamedCase)), "secret"));
    }

    @Test
    public void aCheckIsDueSixHoursAfterTheLastTryOrSuccess() throws Exception {
        JsInstalls installs = JsInstalls.of(context);
        assertTrue(installs.checkDue());
        try {
            installs.checkRegistry();
            fail("nothing serves it yet");
        } catch (IOException expected) {
            assertFalse("a failure isn't retried at once", installs.checkDue());
        }
        now += 6 * 3_600_000;
        assertTrue(installs.checkDue());
        list();
        installs.checkRegistry();
        now += 6 * 3_600_000 - 1;
        assertFalse(restart().checkDue());
        now += 1;
        assertTrue(JsInstalls.of(context).checkDue());
    }

    @Test
    public void anUnlistedExtensionIsNeverRevokedAndGoesAtTheNextStart() throws Exception {
        JsManifest.Source test = JsManifest.unlisted("author/tools");
        publish(test, manifest("0.1"), "// test");
        JsInstalls installs = JsInstalls.of(context);
        JsInstalls.Installed installed = installs.install(JsInstalls.download(test));
        installs.store(installed, "k", 1);
        installs.flush(installed);
        list();

        assertTrue(installs.checkRegistry().isEmpty());
        installs.update(Collections.singletonList("test"));

        assertNull(restart().get("test"));
        assertNull("deleted at the restart", JsInstalls.of(context).stored(
                JsInstalls.of(context).install(JsInstalls.download(test)), "k"));
    }

    @Test
    public void anotherUnlistedExtensionStartsWithEmptyStorage() throws Exception {
        JsManifest.Source first = JsManifest.unlisted("author/one");
        JsManifest.Source second = JsManifest.unlisted("author/two");
        publish(first, manifest("1"), "// one");
        publish(second, manifest("1"), "// two");
        JsInstalls installs = JsInstalls.of(context);
        JsInstalls.Installed one = installs.install(JsInstalls.download(first));
        installs.store(one, "secret", "of one");
        installs.flush(one);
        assertEquals("of one", installs.stored(installs.install(JsInstalls.download(first)), "secret"));

        assertNull(installs.stored(installs.install(JsInstalls.download(second)), "secret"));
    }

    @Test
    public void storageHoldsFiveMiBPerExtension() throws Exception {
        JsInstalls.Installed installed = install();
        JsInstalls installs = JsInstalls.of(context);
        String megabyte = "x".repeat(1024 * 1024 - 20);
        for (int i = 0; i < 5; i++) installs.store(installed, "k" + i, megabyte);

        try {
            installs.store(installed, "more", megabyte);
            fail("over 5 MiB");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("5 MiB"));
        }
        installs.store(installed, "k0", megabyte); // replacing doesn't count twice
        installs.store(installed, "k1", null);
        installs.store(installed, "more", new JSONObject().put("nested", new JSONArray().put(1).put("two")));
        installs.store(installed, "text", "{\"not\": \"parsed\"}");
        installs.flush(installed);

        JsInstalls reloaded = restart();
        JsInstalls.Installed again = reloaded.get(ID);
        assertNull(reloaded.stored(again, "k1"));
        assertEquals(megabyte, reloaded.stored(again, "k0"));
        assertEquals("{\"nested\":[1,\"two\"]}", reloaded.stored(again, "more").toString());
        assertEquals("{\"not\": \"parsed\"}", reloaded.stored(again, "text"));
    }

    @Test
    public void storageHoldsTenThousandKeys() throws Exception {
        JsInstalls.Installed installed = install();
        JsInstalls installs = JsInstalls.of(context);
        for (int i = 0; i < 10_000; i++) installs.store(installed, "k" + i, 1);

        try {
            installs.store(installed, "one more", 1);
            fail("over 10,000 keys");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("10,000 keys"));
        }
        installs.store(installed, "k0", 2); // replacing adds none
        installs.store(installed, "k1", null);
        installs.store(installed, "one more", 1);
    }

    @Test
    public void settingsKeepSavedValuesOverDefaults() throws Exception {
        publish(source, manifest("1.0.0").put("settings", new JSONArray()
                .put(new JSONObject().put("id", "shortest").put("type", "text").put("title", "S").put("default", "60"))
                .put(new JSONObject().put("id", "on").put("type", "toggle").put("title", "On"))
                .put(new JSONObject().put("id", "go").put("type", "button").put("title", "Go"))), "//");
        JsInstalls installs = JsInstalls.of(context);
        JsInstalls.Installed installed = install();
        assertEquals("{\"shortest\":\"60\",\"on\":false}", installs.settings(installed).toString());

        installs.setSetting(installed, "shortest", "90");
        installs.setSetting(installed, "on", true);

        assertEquals("{\"shortest\":\"90\",\"on\":true}", restart().settings(JsInstalls.of(context).get(ID)).toString());
    }

    @Test
    public void listingsShowEachManifestAndWhatNeedsANewerSpicetify() throws Exception {
        JsManifest.Source newer = entry("too-new", "someone/new");
        JsManifest.Source broken = entry("broken", "someone/broken");
        publish(newer, manifest("1").put("api", 2), "//");
        publish(broken, new JSONObject(), "//");
        list(source.toJson(), newer.toJson(), broken.toJson(), entry("missing", "someone/gone").toJson());
        JsInstalls installs = JsInstalls.of(context);
        installs.checkRegistry();

        List<JsInstalls.Listing> listings = installs.fetchListings(Runnable::run);

        assertEquals(2, listings.size());
        assertEquals("Skip short", listings.get(0).manifest.name);
        assertNull(listings.get(1).manifest);
        assertEquals("too-new", listings.get(1).source.id);
        assertEquals("cached for the next time", 2, restart().listings().size());
    }

    private JsInstalls.Installed install() throws Exception {
        return JsInstalls.of(context).install(JsInstalls.download(source));
    }

    private JsInstalls restart() {
        JsInstalls.forget();
        return JsInstalls.of(context);
    }

    static JsManifest.Source entry(String id, String repo) throws Exception {
        return JsManifest.Source.of(new JSONObject().put("id", id).put("repo", repo).put("branch", "main"));
    }

    private static JSONObject manifest(String version) throws Exception {
        return JsManifestTest.manifest().put("version", version).put("permissions", new JSONArray().put("player.read"));
    }

    private void publish(JsManifest.Source source, JSONObject manifest, String script) {
        files.put(source.url("spicetify-android.json"), manifest.toString().getBytes(UTF_8));
        files.put(source.url("main.js"), script.getBytes(UTF_8));
    }

    private void list(JSONObject... entries) throws Exception {
        files.put(REGISTRY, new JSONObject().put("version", 1).put("extensions", new JSONArray(Arrays.asList(entries)))
                .toString().getBytes(UTF_8));
    }
}
