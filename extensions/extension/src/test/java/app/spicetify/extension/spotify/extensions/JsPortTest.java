package app.spicetify.extension.spotify.extensions;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;
import android.widget.LinearLayout;
import app.spicetify.extension.spotify.settings.PatchSettings;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowToast;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class JsPortTest {
    private static final String PORT = "js:skip-short";

    private final Context context = RuntimeEnvironment.getApplication();
    private final List<String> run = new ArrayList<>();
    private final Map<String, byte[]> files = new HashMap<>();
    private final Supplier<Handler> threads = JsSandbox.threads;
    private final BiConsumer<WebView, String> evaluator = JsSandbox.evaluator;
    private final JsInstalls.Fetcher fetcher = JsInstalls.fetcher;
    private JsManifest.Source source;

    @Before
    public void setUp() throws Exception {
        Extensions.setAppContext(context);
        JsSandbox.forget();
        JsInstalls.forget();
        JsSandbox.threads = () -> new Handler(Looper.getMainLooper());
        JsSandbox.evaluator = (view, script) -> run.add(script);
        JsInstalls.fetcher = (url, max) -> {
            byte[] body = files.get(url);
            if (body == null) throw new FileNotFoundException(url);
            return body;
        };
        source = JsInstallsTest.entry("skip-short", "someone/skip-short");
        publish(manifest());
        files.put(source.url("main.js"), "//".getBytes(UTF_8));
    }

    @After
    public void tearDown() {
        Extensions.setOn(context, PORT, false);
        idle();
        Extensions.PORTS.removeIf(port -> port.id.startsWith("js:"));
        JsSandbox.forget();
        JsSandbox.threads = threads;
        JsSandbox.evaluator = evaluator;
        JsInstalls.fetcher = fetcher;
        JsInstalls.forget();
    }

    @Test
    public void itsMenuItemsJoinTheSpicetifySheetUnderItsName() throws Exception {
        ActivityTracker.install(context);
        Robolectric.buildActivity(Activity.class).setup();
        turnOn();
        ready();
        Object track = new ExtensionMenusTest.Track(new ExtensionMenusTest.Metadata("spotify:track:a"));
        assertTrue(ExtensionMenus.trackItems(track).stream().anyMatch(item -> "more".equals(item[0])));

        ExtensionMenus.onTrackItem("more", track);
        idle();
        Dialog sheet = ShadowDialog.getLatestDialog();
        List<String> texts = ExtensionMenusTest.texts(sheet);
        assertEquals("Skip short (by someone)", texts.get(texts.indexOf("Never skip this song") + 1));
        ExtensionMenusTest.tap(sheet, "Never skip this song");
        idle();

        String delivered = delivered("menu");
        assertTrue(delivered, delivered.contains("\"id\":\"keep\"") && delivered.contains("spotify:track:a"));
        assertFalse("only the declared menus",
                ExtensionMenus.artistItems(new ExtensionMenusTest.Artist(
                        new ExtensionMenusTest.Metadata("spotify:artist:a"))).stream().anyMatch(i -> "more".equals(i[0])));
    }

    @Test
    public void anExtensionThatLeftTheRegistryIsStoppedSwitchedOffAndSaid() throws Exception {
        turnOn();
        ready();
        list();

        JsPort.check(context);
        idle();

        assertFalse(Extensions.isOn(context, PORT));
        assertTrue(run.contains("stop(\"skip-short\")") || JsSandbox.webView() == null);
        assertEquals("its port stays", "Skip short (by someone)", Extensions.title(PORT));
        assertEquals(1, JsInstalls.of(context).notices.size());
        assertTrue(ShadowToast.getTextOfLatestToast().startsWith("Skip short (by someone) left the registry"));
        Extensions.setOn(context, PORT, true);
        idle();
        assertFalse("it can't be switched back on", Extensions.isOn(context, PORT));
    }

    @Test
    public void checkingFetchesUpdatesForWhatIsOn() throws Exception {
        turnOn();
        list(source.toJson());
        publish(manifest().put("version", "2.0.0").put("permissions", new JSONArray().put("library.read")));

        JsPort.check(context);

        JsInstalls installs = JsInstalls.of(context);
        assertEquals("2.0.0", installs.pending(installs.get("skip-short")).version);
    }

    @Test
    public void loadingAddsAPortEachAndAppliesTheCachedRegistry() throws Exception {
        JsInstalls.of(context).install(JsInstalls.download(source));
        list(source.toJson());
        JsInstalls.of(context).checkRegistry();
        JsInstalls.forget();

        JsPort.load(context);

        assertEquals("Skip short (by someone)", Extensions.title(PORT));
        assertEquals("Skips short songs.", Extensions.description(PORT));
        assertFalse("not among Android's own", Extensions.androidOnly().contains(PORT));

        list();
        JsInstalls.of(context).checkRegistry();
        JsInstalls.forget();
        Extensions.PORTS.removeIf(port -> port.id.startsWith("js:"));
        JsPort.load(context);
        assertFalse(Extensions.PORTS.stream().anyMatch(port -> port.id.equals(PORT)));
    }

    @Test
    public void turningOnAReinstallReplacesThePortAndItsWorker() throws Exception {
        turnOn();
        ready();
        run.clear();
        publish(manifest().put("name", "Skip shorter"));

        turnOn();

        assertEquals(1, Extensions.PORTS.stream().filter(port -> port.id.equals(PORT)).count());
        assertEquals("Skip shorter (by someone)", Extensions.title(PORT));
        ready();
        assertTrue("the old worker stopped first", run.stream().anyMatch(s -> s.startsWith("start(\"skip-short\"")));
    }

    @Test
    public void itsSheetSaysWhoMadeItShowsItsSettingsAndWhatItCanDo() throws Exception {
        turnOn();
        ready();
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        LinearLayout rows = new LinearLayout(activity);
        LinearLayout whileOn = new LinearLayout(activity);

        Extensions.settingsRows(PORT, rows, whileOn);

        List<String> texts = ExtensionMenusTest.texts(rows);
        assertTrue(texts.toString(), texts.contains("By someone. Never type your password here."));
        assertTrue(texts.contains("Shortest song (seconds)"));
        assertTrue(texts.contains("Only albums"));
        assertTrue(texts.contains("What it can do"));
        assertEquals("a button only while on", "Reset", ExtensionMenusTest.texts(whileOn).get(0));
        assertFalse(texts.contains("Review update"));

        ExtensionMenusTest.tap(whileOn, "Reset");
        assertTrue(delivered("button").contains("\"data\":\"reset\""));

        ExtensionMenusTest.tap(rows, "Shortest song (seconds)");
        assertTrue("the editing sheet names the extension", ExtensionMenusTest.texts(ShadowDialog.getLatestDialog())
                .contains("For Skip short (by someone). Never type your password here."));
        ShadowDialog.getLatestDialog().cancel();

        ExtensionMenusTest.tap(rows, "What it can do");
        List<String> can = ExtensionMenusTest.texts(ShadowDialog.getLatestDialog());
        assertTrue(can.toString(), can.contains("Skip short (by someone)"));
        assertTrue(can.contains("See what you're playing"));
        assertTrue(can.contains("Connect to example.com"));
        assertTrue(can.contains("It can send what it sees to these sites."));
        assertTrue(can.contains("Add items to song, artist or playlist menus"));
    }

    @Test
    public void anUpdateAskingForMoreIsReviewedAndRaisesTheRestartBar() throws Exception {
        PatchSettings.initialize(context);
        turnOn();
        publish(manifest().put("version", "2.0.0").put("permissions", new JSONArray().put("library.read")));
        list(source.toJson());
        JsPort.check(context);
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        LinearLayout rows = new LinearLayout(activity);

        Extensions.settingsRows(PORT, rows, new LinearLayout(activity));
        ExtensionMenusTest.tap(rows, "Review update");
        Dialog sheet = ShadowDialog.getLatestDialog();
        assertTrue(ExtensionMenusTest.texts(sheet).contains("Read your playlists, albums and Liked Songs"));
        assertTrue(ExtensionMenusTest.texts(sheet).contains("Update Skip short (by someone)?"));
        ExtensionMenusTest.tap(sheet, "Update");
        idle();

        assertTrue(PatchSettings.restartRequired());
        assertTrue(ExtensionMenusTest.texts(rows).contains("Updates when Spotify restarts"));
        JsInstalls.forget();
        assertEquals(Collections.singleton("library.read"),
                JsInstalls.of(context).get("skip-short").grant.permissions);
    }

    private void turnOn() throws Exception {
        JsPort.turnOn(context, JsInstalls.of(context).install(JsInstalls.download(source)));
        idle();
    }

    private void ready() {
        JsSandbox.SpicetifyHost host =
                (JsSandbox.SpicetifyHost) shadowOf(JsSandbox.webView()).getJavascriptInterface("SpicetifyHost");
        host.message("!probe", "{\"probe\":[]}");
        idle();
        host.message("skip-short", "{\"ready\":true}");
        idle();
    }

    private String delivered(String event) {
        for (int i = run.size() - 1; i >= 0; i--) {
            if (run.get(i).contains("\"event\":\"" + event + "\"")) return run.get(i);
        }
        throw new AssertionError("no " + event + " event in " + run);
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static JSONObject manifest() throws Exception {
        return JsManifestTest.manifest().put("name", "Skip short")
                .put("permissions", new JSONArray().put("player.read")).put("hosts", new JSONArray().put("example.com"))
                .put("menus", new JSONArray().put(new JSONObject().put("id", "keep")
                        .put("on", new JSONArray().put("track")).put("title", "Never skip this song")))
                .put("settings", new JSONArray()
                        .put(new JSONObject().put("id", "shortest").put("type", "text")
                                .put("title", "Shortest song (seconds)").put("default", "60"))
                        .put(new JSONObject().put("id", "albums").put("type", "toggle").put("title", "Only albums"))
                        .put(new JSONObject().put("id", "reset").put("type", "button").put("title", "Reset")));
    }

    private void publish(JSONObject manifest) {
        files.put(source.url("spicetify-android.json"), manifest.toString().getBytes(UTF_8));
    }

    private void list(JSONObject... entries) throws Exception {
        files.put(JsInstalls.REGISTRY_URL, new JSONObject().put("version", 1)
                .put("extensions", new JSONArray(java.util.Arrays.asList(entries))).toString().getBytes(UTF_8));
    }
}
