package app.spicetify.extension.spotify.extensions;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebSettings;
import android.webkit.WebView;
import java.io.FileNotFoundException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowWebView;

/** The sandbox's Java side. Robolectric's WebView runs no JavaScript, so nothing here proves the sandbox. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class JsSandboxTest {
    private final Context context = RuntimeEnvironment.getApplication();
    /** Every JavaScript the page was asked to run. */
    private final List<String> run = new ArrayList<>();
    private final Supplier<Handler> threads = JsSandbox.threads;
    private final BiConsumer<WebView, String> evaluator = JsSandbox.evaluator;
    private final JsInstalls.Fetcher fetcher = JsInstalls.fetcher;

    @Before
    public void setUp() throws Exception {
        Extensions.setAppContext(context);
        JsSandbox.forget();
        JsInstalls.forget();
        JsSandbox.threads = () -> new Handler(Looper.getMainLooper());
        JsSandbox.evaluator = (view, script) -> run.add(script);
        byte[] manifest = JsManifestTest.manifest().put("menus", new JSONArray().put(new JSONObject().put("id", "m")
                .put("on", new JSONArray().put("track")).put("title", "Keep"))).toString().getBytes(UTF_8);
        JsInstalls.fetcher = (url, max) -> {
            if (url.endsWith("spicetify-android.json")) return manifest;
            if (url.endsWith("main.js")) return "spicetify.on('menu', () => {});".getBytes(UTF_8);
            throw new FileNotFoundException(url);
        };
        for (String id : new String[] {"ext", "two"}) {
            JsInstalls.of(context).install(JsInstalls.download(JsInstallsTest.entry(id, "a/" + id)));
        }
    }

    @After
    public void tearDown() {
        JsSandbox.stop("ext");
        JsSandbox.stop("two");
        idle();
        JsSandbox.forget();
        JsSandbox.threads = threads;
        JsSandbox.evaluator = evaluator;
        JsInstalls.fetcher = fetcher;
        JsInstalls.forget();
        Extensions.preferences(context).edit().remove(JsSandbox.CRASHES).commit();
    }

    @Test
    public void theWebViewIsLockedDownAndTheOnlyDoorIsTheTwoHostMethods() throws Exception {
        start("ext");
        WebView view = JsSandbox.webView();

        WebSettings settings = view.getSettings();
        assertTrue(settings.getJavaScriptEnabled());
        assertTrue(settings.getBlockNetworkLoads());
        assertFalse(settings.getAllowFileAccess());
        assertFalse(settings.getAllowContentAccess());
        assertFalse(settings.getAllowFileAccessFromFileURLs());
        assertFalse(settings.getAllowUniversalAccessFromFileURLs());
        assertFalse(settings.getDomStorageEnabled());
        assertFalse(settings.getDatabaseEnabled());
        assertFalse(settings.supportMultipleWindows());
        assertFalse(settings.getJavaScriptCanOpenWindowsAutomatically());
        ShadowWebView.LoadDataWithBaseURL loaded = shadowOf(view).getLastLoadDataWithBaseURL();
        assertEquals("https://sandbox.spicetify.invalid/", loaded.baseUrl);
        assertTrue(loaded.data.contains("content=\"default-src 'none'; script-src 'unsafe-inline'; worker-src data:\""));
        assertTrue("the probe runs first", loaded.data.contains("start(\"!probe\", \"data:text/javascript"));

        List<String> doors = new ArrayList<>();
        for (java.lang.reflect.Method method : JsSandbox.SpicetifyHost.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(JavascriptInterface.class)) doors.add(method.getName());
        }
        java.util.Collections.sort(doors);
        assertEquals(java.util.Arrays.asList("failed", "message"), doors);
        assertTrue(shadowOf(view).getJavascriptInterface("SpicetifyHost") instanceof JsSandbox.SpicetifyHost);
    }

    @Test
    public void noExtensionRunsUntilTheProbeComesBackClean() {
        start("ext");
        assertFalse(ran("start(\"ext\""));

        send("!probe", "{\"probe\":[]}");

        assertTrue(ran("stop(\"!probe\")"));
        String started = find("start(\"ext\"");
        String url = started.substring(started.indexOf("data:"), started.length() - 2);
        String source = new String(Base64.decode(url.substring(url.indexOf(',') + 1).replace("\\/", "/"), Base64.DEFAULT),
                UTF_8);
        assertTrue("the prelude first", source.startsWith(JsScripts.PRELUDE));
        assertTrue(source.endsWith("spicetify.on('menu', () => {});"));
    }

    @Test
    public void aSandboxLeftOpenRunsNothingUntilSpotifyRestarts() {
        start("ext");

        send("!probe", "{\"probe\":[\"eval\",\"fetch\"]}");

        assertFalse(ran("start(\"ext\""));
        assertTrue(status("ext"), status("ext").contains("can't sandbox") && status("ext").contains("eval"));
        assertNull(JsSandbox.webView());
        JsSandbox.stop("ext");
        start("ext");
        assertNull("not even after switching it off and on", JsSandbox.webView());
    }

    @Test
    public void aProbeThatNeverAnswersFailsClosed() {
        start("ext");

        idle(Duration.ofMillis(JsSandbox.PROBE_MILLIS));

        assertFalse(ran("start(\"ext\""));
        assertTrue(status("ext"), status("ext").contains("didn't start"));
        assertNull(JsSandbox.webView());
    }

    @Test
    public void messagesDriveTheApiOnlyForRunningWorkers() {
        launch("ext");

        send("ext", "{\"ready\":true}");

        assertTrue(status("ext"), status("ext").startsWith("On, started in "));
        assertTrue(find("deliver(\"ext\"").contains("\"event\":\"settings\""));
        run.clear();
        send("other", "{\"call\":1,\"method\":\"storage.get\",\"args\":[\"k\"]}");
        send("ext", "not json");
        send("ext", "[1]");
        send("ext", "{\"call\":1,\"method\":\"storage.get\",\"args\":[\"k\"]}");
        assertEquals(1, run.size());
        assertTrue(run.get(0).startsWith("deliver(\"ext\",{"));
        assertTrue(run.get(0).contains("\"reply\":1"));
        send("ext", "{\"error\":\"boom\\nline\"}");
        assertEquals("Error: boom line", status("ext"));
    }

    @Test
    public void callsBeforeReadyAreIgnored() {
        launch("ext");

        send("ext", "{\"call\":1,\"method\":\"storage.get\",\"args\":[\"k\"]}");

        assertFalse(ran("deliver(\"ext\""));
    }

    @Test
    public void tapsWaitForReadyTwentyAtMost() {
        start("ext");
        for (int i = 0; i < 25; i++) JsSandbox.menu("ext", "m", "spotify:track:" + i);
        idle();
        send("!probe", "{\"probe\":[]}");
        assertFalse(ran("deliver(\"ext\""));

        send("ext", "{\"ready\":true}");

        List<String> delivered = new ArrayList<>();
        for (String script : run) if (script.startsWith("deliver(\"ext\"")) delivered.add(script);
        assertTrue(delivered.get(0).contains("\"event\":\"settings\""));
        assertEquals(21, delivered.size());
        assertTrue("the oldest went", delivered.get(1).contains("spotify:track:5\""));
    }

    @Test
    public void aWorkerThatStopsAnsweringIsStoppedUntilSwitchedOffAndOn() {
        launch("ext");
        send("ext", "{\"ready\":true}");
        ackAll("ext");
        launchSecond();

        // "ext" keeps answering and "two" never does.
        for (int i = 0; i < 3; i++) {
            idle(Duration.ofMillis(JsSandbox.PING_MILLIS));
            ackAll("ext");
        }

        assertEquals("Stopped: not responding", status("two"));
        assertTrue(ran("stop(\"two\")"));
        assertFalse(ran("stop(\"ext\")"));
        assertTrue(status("ext").startsWith("On"));
        run.clear();
        JsSandbox.start(context, "two", true); // as when the core restarts
        idle();
        assertFalse(ran("start(\"two\""));
        JsSandbox.stop("two");
        start("two");
        assertTrue(ran("start(\"two\""));
    }

    @Test
    public void theWatchdogNeedsTwoMissesInARow() {
        JsSandbox.Watchdog watchdog = new JsSandbox.Watchdog();
        watchdog.sent(1, 0);
        watchdog.sent(2, 30_000);
        assertFalse(watchdog.dead(9_999));
        assertFalse(watchdog.dead(10_000));
        watchdog.answered(2);
        watchdog.sent(3, 60_000);
        assertFalse("the answer to 2 ended the run of misses", watchdog.dead(70_000));
        watchdog.sent(4, 90_000);
        assertTrue(watchdog.dead(100_000));

        JsSandbox.Watchdog late = new JsSandbox.Watchdog();
        late.sent(1, 0);
        assertFalse(late.dead(10_000));
        late.answered(1);
        late.sent(2, 20_000);
        assertTrue("an answer after the deadline doesn't count", late.dead(30_000));
    }

    @Test
    public void floodingOrUnloadableWorkersStopAndLaterErrorsDont() {
        launch("ext");
        launchSecond();
        host().failed("two", "SyntaxError: Unexpected token");
        idle();
        assertEquals("Couldn't run it: SyntaxError: Unexpected token", status("two"));
        send("ext", "{\"ready\":true}");
        host().failed("ext", "Uncaught TypeError");
        idle();
        assertEquals("Error: Uncaught TypeError", status("ext"));
        assertFalse(ran("stop(\"ext\")"));

        host().failed("ext", JsScripts.FLOOD);
        idle();

        assertEquals("Stopped: it sent too many messages", status("ext"));
        assertTrue(ran("stop(\"ext\")"));
    }

    @Test
    public void guessingSequenceNumbersDoesntKeepASilentWorkerAlive() {
        launch("ext");
        send("ext", "{\"ready\":true}");

        for (int round = 0; round < 3; round++) {
            for (int seq = 0; seq < 100; seq++) host().message("ext", "{\"ack\":true,\"seq\":" + seq + "}");
            idle(Duration.ofMillis(JsSandbox.PING_MILLIS));
        }

        assertEquals("Stopped: not responding", status("ext"));
    }

    @Test
    public void aFloodOfBigMessagesStopsItsWorker() {
        launch("ext");
        send("ext", "{\"ready\":true}");
        StringBuilder big = new StringBuilder("{\"x\":\"");
        while (big.length() < (1 << 20) - 2) big.append('a');
        String message = big.append("\"}").toString();

        for (int i = 0; i <= JsSandbox.MAX_IN_A_SECOND / message.length(); i++) send("ext", message);

        assertEquals("Stopped: it sent too much at once", status("ext"));
        assertTrue(ran("stop(\"ext\")"));
    }

    @Test
    public void askingForABigValueOverAndOverStopsItsWorker() throws Exception {
        launch("ext");
        send("ext", "{\"ready\":true}");
        StringBuilder value = new StringBuilder();
        while (value.length() < 1_000_000) value.append('a');
        send("ext", new JSONObject().put("call", 1).put("method", "storage.set")
                .put("args", new JSONArray().put("k").put(value.toString())).toString());

        for (int i = 2; i < 2 + JsSandbox.MAX_OUT_A_SECOND / value.length() + 1; i++) {
            host().message("ext", "{\"call\":" + i + ",\"method\":\"storage.get\",\"args\":[\"k\"]}");
            idle();
            if (status("ext").startsWith("Stopped")) break;
        }

        assertEquals("Stopped: it asked for too much at once", status("ext"));
    }

    @Test
    public void aWorkerAheadOfTheJsThreadIsStoppedBeforeItsBacklogIsRead() {
        launch("ext");
        send("ext", "{\"ready\":true}");
        String message = "{\"call\":1,\"method\":\"storage.set\",\"args\":[\"k\",\"" + "a".repeat(1_000_000) + "\"]}";
        for (int i = 0; i < 12; i++) send("ext", message);
        assertTrue("what's read no longer counts", status("ext").startsWith("On"));
        idle(Duration.ofSeconds(1)); // a new second, so the rate allows 16 and only the backlog can stop it
        run.clear();

        for (int i = 0; i < 4; i++) host().message("ext", message); // nothing reads them in between
        host().message("ext", message);
        idle();

        assertEquals("Stopped: it sent too much at once", status("ext"));
        assertTrue(ran("stop(\"ext\")"));
        assertFalse("none of the backlog was worked through", ran("deliver(\"ext\""));
    }

    @Test
    public void answersPilingUpForTheMainThreadStopTheirWorker() throws Exception {
        launch("ext");
        send("ext", "{\"ready\":true}");
        send("ext", new JSONObject().put("call", 1).put("method", "storage.set")
                .put("args", new JSONArray().put("k").put("a".repeat(1_000_000))).toString());

        // The fake JS thread is the main one, so no answer leaves until every call is read. A second's rate
        // allows 32 of them.
        for (int i = 2; i < 22; i++) {
            host().message("ext", "{\"call\":" + i + ",\"method\":\"storage.get\",\"args\":[\"k\"]}");
        }
        idle();

        assertEquals("Stopped: it asked for too much at once", status("ext"));
    }

    @Test
    public void aRefusedStartStillChecksTheRegistry() {
        Consumer<Context> checker = JsSandbox.checker;
        List<Context> checked = new ArrayList<>();
        JsSandbox.checker = checked::add;
        try {
            Extensions.preferences(context).edit().putInt(JsSandbox.CRASHES, JsSandbox.MAX_CRASHES).commit();

            JsSandbox.start(context, "ext", true);
            idle(Duration.ofMillis(JsSandbox.START_AFTER_CORE_MILLIS));

            assertNull(JsSandbox.webView());
            assertEquals(1, checked.size());
        } finally {
            JsSandbox.checker = checker;
        }
    }

    @Test
    public void twoStopsAtOnceStillWriteBothExtensionsStorage() throws Exception {
        launch("ext");
        send("ext", "{\"ready\":true}");
        start("two");
        send("two", "{\"ready\":true}");
        for (String id : new String[] {"ext", "two"}) {
            send(id, "{\"call\":1,\"method\":\"storage.set\",\"args\":[\"k\",\"" + id + "\"]}");
        }

        JsSandbox.stop("ext");
        JsSandbox.stop("two");
        idle();

        JsInstalls.forget();
        JsInstalls installs = JsInstalls.of(context);
        assertEquals("ext", installs.stored(installs.get("ext"), "k"));
        assertEquals("two", installs.stored(installs.get("two"), "k"));
        assertNull(JsSandbox.webView());
    }

    @Test
    public void aTaskThatThrowsDoesntEndTheJsThread() throws Exception {
        Handler thread = threads.get(); // the real factory
        try {
            java.util.concurrent.CountDownLatch after = new java.util.concurrent.CountDownLatch(1);
            thread.post(() -> {
                throw new OutOfMemoryError("from a script's value");
            });
            thread.post(after::countDown);
            shadowOf(thread.getLooper()).idle();

            assertTrue(after.await(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("Spicetify JS", thread.getLooper().getThread().getName());
        } finally {
            thread.getLooper().quit();
        }
    }

    @Test
    public void aLostRendererRestartsOnceAndASecondLossStops() {
        launch("ext");
        WebView first = JsSandbox.webView();

        lose();

        assertNull(JsSandbox.webView());
        idle(Duration.ofMillis(JsSandbox.RESTART_MILLIS));
        assertNotNull(JsSandbox.webView());
        assertTrue(first != JsSandbox.webView());
        run.clear();
        send("!probe", "{\"probe\":[]}");
        assertTrue(ran("start(\"ext\""));

        lose();
        idle(Duration.ofMinutes(1));

        assertNull(JsSandbox.webView());
        assertTrue(status("ext"), status("ext").contains("crashed twice"));
        JsSandbox.stop("ext");
        start("ext");
        assertNull(JsSandbox.webView());
    }

    @Test
    public void threeStartsThatDidntLastStopAutomaticStarts() {
        Extensions.preferences(context).edit().putInt(JsSandbox.CRASHES, 2).commit();
        JsSandbox.start(context, "ext", true);
        idle(Duration.ofMillis(JsSandbox.START_AFTER_CORE_MILLIS));
        assertEquals("counted before the WebView is made", 3, crashes());
        // Spotify dies here; the next start finds the count at 3.
        JsSandbox.forget();
        JsSandbox.start(context, "ext", true);
        idle(Duration.ofMinutes(1));
        assertNull(JsSandbox.webView());
        assertTrue(status("ext"), status("ext").contains("Switch it off and on"));

        start("ext");

        assertNotNull(JsSandbox.webView());
        assertEquals(1, crashes());
    }

    @Test
    public void aMinuteOfRunningClearsTheCount() {
        Extensions.preferences(context).edit().putInt(JsSandbox.CRASHES, 1).commit();
        JsSandbox.start(context, "ext", true);
        idle(Duration.ofMillis(JsSandbox.START_AFTER_CORE_MILLIS));
        send("!probe", "{\"probe\":[]}");
        assertEquals(2, crashes());

        idle(Duration.ofMillis(JsSandbox.STABLE_MILLIS));

        assertEquals(0, crashes());
    }

    @Test
    public void atSpotifysStartTheWebViewWaitsThreeSecondsAndASwitchDoesnt() {
        JsSandbox.start(context, "ext", true);
        idle(Duration.ofMillis(JsSandbox.START_AFTER_CORE_MILLIS - 1));
        assertNull(JsSandbox.webView());
        idle(Duration.ofMillis(1));
        assertNotNull(JsSandbox.webView());

        JsSandbox.stop("ext");
        idle();
        assertNull("nothing on, nothing kept", JsSandbox.webView());
        assertEquals(0, crashes());
        start("ext");
        assertNotNull(JsSandbox.webView());
    }

    @Test
    public void startingARunningExtensionDoesNothing() {
        launch("ext");
        start("ext");
        JsSandbox.start(context, "ext", true);
        idle();

        int starts = 0;
        for (String script : run) if (script.startsWith("start(\"ext\"")) starts++;
        assertEquals(1, starts);
    }

    private void start(String id) {
        JsSandbox.start(context, id, false);
        idle();
    }

    private void launch(String id) {
        start(id);
        send("!probe", "{\"probe\":[]}");
    }

    private void launchSecond() {
        start("two");
    }

    private JsSandbox.SpicetifyHost host() {
        return (JsSandbox.SpicetifyHost) shadowOf(JsSandbox.webView()).getJavascriptInterface("SpicetifyHost");
    }

    private void send(String key, String json) {
        host().message(key, json);
        idle();
    }

    /** Answers every ping and event delivered to {@code id} so far. */
    private void ackAll(String id) {
        for (String script : new ArrayList<>(run)) {
            int at = script.indexOf("\"seq\":");
            if (!script.startsWith("deliver(\"" + id + "\"") || at < 0) continue;
            String seq = script.substring(at + 6).split("[,}]")[0];
            host().message(id, "{\"ack\":true,\"seq\":" + seq + "}");
        }
        idle();
    }

    private void lose() {
        WebView view = JsSandbox.webView();
        assertTrue(shadowOf(view).getWebViewClient().onRenderProcessGone(view, new RenderProcessGoneDetail() {
            @Override public boolean didCrash() {
                return true;
            }

            @Override public int rendererPriorityAtExit() {
                return 0;
            }
        }));
        idle();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void idle(Duration time) {
        shadowOf(Looper.getMainLooper()).idleFor(time);
    }

    private boolean ran(String prefix) {
        for (String script : run) if (script.startsWith(prefix)) return true;
        return false;
    }

    private String find(String prefix) {
        for (String script : run) if (script.startsWith(prefix)) return script;
        throw new AssertionError("nothing ran " + prefix);
    }

    private int crashes() {
        return Extensions.preferences(context).getInt(JsSandbox.CRASHES, 0);
    }

    private static String status(String id) {
        return Extensions.latestStatus("js:" + id);
    }
}
