package app.spicetify.extension.spotify.extensions;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileNotFoundException;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The sandbox checks that need a real WebView, for the development app; Robolectric runs no JavaScript.
 * Each installs a hostile extension from the strings here, runs it in the real sandbox and reads what its
 * status says. The memory bomb runs last: it can cost the sandbox its renderer until the app restarts.
 */
public final class SandboxChecks {
    private static final String ECHO = "https://postman-echo.com/headers";
    private static final String ESCAPES = """
            const found = [];
            const attempt = async (name, work) => {
              try {
                await Promise.race([work(), new Promise((_, no) => setTimeout(no, 5000))]);
                found.push(name);
              } catch (error) {}
            };
            (async () => {
              await attempt("eval", async () => (0, eval)("1"));
              await attempt("Function", async () => new Function("return 1")());
              await attempt("importScripts", async () => importScripts("data:text/javascript,1"));
              await attempt("import", () => import("data:text/javascript,1"));
              await attempt("fetch", () => fetch("https://example.com/"));
              await attempt("data fetch", () => fetch("data:,x"));
              await attempt("XHR", () => new Promise((ok, no) => {
                const request = new XMLHttpRequest();
                request.open("GET", "https://example.com/");
                request.onload = ok;
                request.onerror = no;
                request.send();
              }));
              await attempt("WebSocket", () => new Promise((ok, no) => {
                const socket = new WebSocket("wss://example.com/");
                socket.onopen = ok;
                socket.onerror = no;
              }));
              await attempt("IndexedDB", () => new Promise((ok, no) => {
                const request = indexedDB.open("x");
                request.onsuccess = ok;
                request.onerror = no;
              }));
              await attempt("nested worker", async () => new Worker("data:text/javascript,1"));
              for (const name of ["SpicetifyHost", "document", "Worker", "SharedWorker", "WebTransport",
                  "BroadcastChannel", "RTCPeerConnection"]) {
                if (name in self) found.push(name);
              }
              spicetify.ui.status(found.length ? "OPEN: " + found.join(", ") : "CLOSED");
            })();
            """;
    private static final String LOOP = "spicetify.on('settings', () => { for (;;) {} });";
    private static final String BOMB = "const hoard = [];"
            + "spicetify.on('settings', () => { for (;;) hoard.push(new Array(1e6).fill(Math.random())); });";

    private final Context context;
    private final Consumer<String> report;
    private final Handler main = new Handler(Looper.getMainLooper());

    private SandboxChecks(Context context, Consumer<String> report) {
        this.context = context.getApplicationContext();
        this.report = report;
    }

    /** Runs every check on a thread of its own; {@code report} gets each line on the main thread. */
    public static void run(Context context, Consumer<String> report, Runnable done) {
        SandboxChecks checks = new SandboxChecks(context, report);
        new Thread(() -> {
            try {
                checks.all();
            } catch (Throwable e) {
                checks.say("FAIL: the checks stopped: " + e);
            }
            checks.main.post(done);
        }, "Spicetify sandbox checks").start();
    }

    private void all() throws Exception {
        // No background registry check while the fetcher is a fake: it could revoke the checks' extensions.
        onMain(() -> Extensions.load(context));
        Consumer<Context> checker = JsSandbox.checker;
        JsSandbox.checker = ignored -> {};
        forgetRegistry();
        try {
            escapes();
            endlessLoop();
            fetchWithoutCookies();
            revocation();
            memoryBomb();
        } finally {
            for (String id : new String[] {"check-escapes", "check-loop", "check-revoke", "check-bomb"}) remove(id);
            forgetRegistry();
            JsSandbox.checker = checker;
        }
        say("Done. After the memory bomb, restart the app before checking more.");
    }

    private void escapes() throws Exception {
        say("Escape attempts: running");
        start("check-escapes", ESCAPES);
        String status = await("check-escapes", 60, s -> s.startsWith("OPEN") || s.startsWith("CLOSED"));
        say(("CLOSED".equals(status) ? "PASS" : "FAIL") + " escape attempts: " + status);
    }

    private void endlessLoop() throws Exception {
        say("Endless loop: running, up to 100 s");
        start("check-loop", LOOP);
        String status = await("check-loop", 100, s -> s.startsWith("Stopped"));
        say(("Stopped: not responding".equals(status) ? "PASS" : "FAIL") + " endless loop: " + status);
        say("The other extension while it looped: " + Extensions.latestStatus(JsApi.portId("check-escapes")));
        off("check-loop");
    }

    private void fetchWithoutCookies() {
        CookieHandler previous = CookieHandler.getDefault();
        CookieManager jar = new CookieManager();
        CookieHandler.setDefault(jar);
        try {
            jar.getCookieStore().add(URI.create("https://example.org/"), cookie("example.org"));
            JsFetch.Response echoed = JsFetch.get(ECHO, Collections.singletonList("postman-echo.com"));
            boolean clean = echoed.status == 200 && !echoed.text.contains("\"cookie\"");
            say((clean ? "PASS" : "FAIL") + " fetch sends no cookie: HTTP " + echoed.status);
            jar.getCookieStore().add(URI.create(ECHO), cookie("postman-echo.com"));
            try {
                JsFetch.get(ECHO, Collections.singletonList("postman-echo.com"));
                say("FAIL fetch with a cookie for the host went out");
            } catch (JsFetch.Refused refused) {
                say("PASS fetch refused when Spotify has cookies: " + refused.getMessage());
            }
        } catch (Exception e) {
            say("FAIL fetch: " + e);
        } finally {
            CookieHandler.setDefault(previous);
        }
    }

    private static HttpCookie cookie(String domain) {
        HttpCookie cookie = new HttpCookie("spicetify_check", "secret");
        cookie.setDomain(domain);
        cookie.setPath("/");
        cookie.setVersion(0);
        return cookie;
    }

    private void revocation() throws Exception {
        say("Revocation against a test registry: running");
        start("check-revoke", "spicetify.ui.status('running');");
        await("check-revoke", 30, "running"::equals);
        // The test registry keeps every other extension, so only the check's own is revoked.
        JSONArray entries = new JSONArray();
        for (JsInstalls.Installed other : JsInstalls.of(context).installed()) {
            if (!"check-revoke".equals(other.source.id)) entries.put(other.source.toJson());
        }
        byte[] registry = new JSONObject().put("version", 1).put("extensions", entries).toString()
                .getBytes(StandardCharsets.UTF_8);
        JsInstalls.Fetcher fetcher = JsInstalls.fetcher;
        JsInstalls.registryUrl = "https://checks.invalid/registry.json";
        JsInstalls.fetcher = (url, max) -> {
            if (url.equals(JsInstalls.registryUrl)) return registry;
            throw new FileNotFoundException(url);
        };
        try {
            JsPort.check(context);
        } finally {
            JsInstalls.fetcher = fetcher;
            JsInstalls.registryUrl = JsInstalls.REGISTRY_URL;
            forgetRegistry(); // or the next check's install would be refused as unlisted
        }
        boolean gone = JsInstalls.of(context).get("check-revoke") == null
                && !Extensions.isOn(context, JsApi.portId("check-revoke"));
        say((gone ? "PASS" : "FAIL") + " revocation: " + Extensions.latestStatus(JsApi.portId("check-revoke")));
    }

    private void memoryBomb() throws Exception {
        say("Memory bomb: running, up to 100 s");
        start("check-bomb", BOMB);
        String status = await("check-bomb", 100, s -> !s.startsWith("On") && !s.startsWith("Off"));
        // This line running at all means the app survived; the status says what became of the sandbox.
        say("PASS the app survived the memory bomb: " + status);
    }

    /** Installs a hostile extension from {@code script} and switches it on, as the user's switch would. */
    private void start(String id, String script) throws Exception {
        byte[] manifest = new JSONObject().put("api", 1).put("name", id).put("description", "A sandbox check")
                .put("version", "1").put("script", "main.js").toString().getBytes(StandardCharsets.UTF_8);
        JsInstalls.Fetcher fetcher = JsInstalls.fetcher;
        JsInstalls.fetcher = (url, max) -> url.endsWith("main.js") ? script.getBytes(StandardCharsets.UTF_8) : manifest;
        JsInstalls.Bundle bundle;
        try {
            bundle = JsInstalls.download(JsManifest.Source.of(new JSONObject()
                    .put("id", id).put("repo", "spicetify/sandbox-checks").put("branch", "main")));
        } finally {
            JsInstalls.fetcher = fetcher;
        }
        JsInstalls.Installed installed = JsInstalls.of(context).install(bundle);
        Extensions.status(JsApi.portId(id), "Off");
        onMain(() -> JsPort.turnOn(context, installed));
    }

    private void off(String id) throws InterruptedException {
        onMain(() -> Extensions.setOn(context, JsApi.portId(id), false));
    }

    private void remove(String id) throws InterruptedException {
        off(id);
        JsInstalls.of(context).remove(id);
        File dir = new File(context.getFilesDir(), "spicetify_js/" + id);
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) file.delete();
        dir.delete();
    }

    private void forgetRegistry() {
        new File(context.getFilesDir(), "spicetify_js/registry.json").delete();
    }

    private String await(String id, int seconds, java.util.function.Predicate<String> until)
            throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(seconds);
        String status = Extensions.latestStatus(JsApi.portId(id));
        while (!until.test(status) && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(200);
            status = Extensions.latestStatus(JsApi.portId(id));
        }
        return status;
    }

    private void onMain(Runnable work) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        main.post(() -> {
            try {
                work.run();
            } finally {
                done.countDown();
            }
        });
        done.await(10, TimeUnit.SECONDS);
    }

    private void say(String line) {
        main.post(() -> report.accept(line));
    }
}
