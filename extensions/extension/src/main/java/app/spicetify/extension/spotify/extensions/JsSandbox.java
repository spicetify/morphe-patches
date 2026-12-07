package app.spicetify.extension.spotify.extensions;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * The one hidden WebView that runs community extensions, only while one is on: our host page, one Web
 * Worker per extension, and {@link SpicetifyHost}, the page's only door to Java. It needs Android 8, the
 * first to let an app survive a lost WebView renderer.
 * <p>
 * Its state lives on the "Spicetify JS" thread; only the WebView is touched on the main thread. A probe
 * worker checks the sandbox before the first extension starts. A watchdog stops a worker that stops
 * answering, a lost renderer restarts the sandbox once, and a crash counter keeps a script that takes
 * Spotify down while it starts from doing it on every start.
 */
@TargetApi(26)
final class JsSandbox {
    static final long START_AFTER_CORE_MILLIS = 3_000;
    static final long PROBE_MILLIS = 10_000;
    static final long PING_MILLIS = 30_000;
    static final long ANSWER_MILLIS = 10_000;
    static final long STABLE_MILLIS = 60_000;
    static final long RESTART_MILLIS = 5_000;
    static final int MAX_CRASHES = 3;
    static final String CRASHES = "js_crashes";
    private static final int MAX_WAITING = 20;
    // Characters a second a worker may send and be sent: far over any real use, far under what fills memory.
    static final int MAX_IN_A_SECOND = 16 << 20;
    static final int MAX_OUT_A_SECOND = 32 << 20;
    // And characters queued for the other thread, which a rate alone lets pile up until memory runs out. The
    // prelude keeps its calls under 3 MiB, and one answer to fetch can be 8 MiB once spelled out as JSON.
    private static final int MAX_IN_QUEUED = 4 << 20;
    private static final int MAX_OUT_QUEUED = 16 << 20;

    /** The thread a new sandbox runs on, and how JavaScript reaches the page; tests replace them. */
    static Supplier<Handler> threads = JsSandbox::thread;
    static BiConsumer<WebView, String> evaluator = (view, script) -> view.evaluateJavascript(script, null);
    /** Checks the registry in the background; {@code JsPort} sets it. */
    static volatile Consumer<Context> checker = context -> {};

    private static final Object LOCK = new Object();
    /** The sandbox while any extension is on, else null. Guarded by LOCK. */
    private static JsSandbox running;
    // Both last until Spotify restarts.
    private static int losses;
    private static boolean unsandboxable;

    /** One extension that's on: its worker once launched, and what waits for it to be ready. */
    private static final class Worker {
        boolean launched;
        boolean ready;
        long started;
        final Watchdog watchdog = new Watchdog();
        final ArrayDeque<JSONObject> waiting = new ArrayDeque<>();
        final Budget sent = new Budget();
    }

    /** The characters counted in the current second, and those still queued for the other thread. */
    private static final class Budget {
        private long since;
        private long chars;
        final AtomicInteger queued = new AtomicInteger();

        synchronized boolean take(int length, long max) {
            long now = SystemClock.uptimeMillis();
            if (now - since >= 1000) {
                since = now;
                chars = 0;
            }
            chars += length;
            return chars <= max;
        }
    }

    /** Each ping and event wants an answer within 10 s; two missed in a row stop the worker. */
    static final class Watchdog {
        private final LinkedHashMap<Integer, Long> due = new LinkedHashMap<>();
        private int missed;

        void sent(int seq, long now) {
            due.put(seq, now + ANSWER_MILLIS);
        }

        void answered(int seq) {
            if (due.remove(seq) != null) missed = 0;
        }

        boolean dead(long now) {
            for (Iterator<Long> deadlines = due.values().iterator(); deadlines.hasNext(); ) {
                if (deadlines.next() > now) break; // sent in order, so the rest are later
                deadlines.remove();
                missed++;
            }
            return missed >= 2;
        }
    }

    private final Context context;
    private final Handler thread;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final JsInstalls installs;
    private final JsApi api;
    /** The ids that are on, changed under LOCK as the switches change. */
    private final Set<String> wanted = new LinkedHashSet<>();
    private final Map<String, Worker> workers = new HashMap<>();
    /** Stopped by the watchdog, a flood or a script that won't load, until switched off. */
    private final Set<String> halted = new HashSet<>();
    private final Runnable reconcile = guarded(this::reconcile);
    private final Runnable ping = guarded(this::ping);
    private final Runnable probeTimeout = guarded(() -> fail("The sandbox didn't start"));
    private final Runnable stable = guarded(() -> crashes(0));
    /** The WebView, touched on the main thread only. */
    private WebView view;
    /** Whether one was asked for; its generation drops what an older page still sends. */
    private boolean hasView;
    private int generation;
    private boolean probed;
    /** No WebView before this uptime: Spotify gets 3 s once its core is up. */
    private long notBefore;
    private long began;
    private long viewMillis;
    /** Ping and event numbers a script can't guess, so only one that got them can answer them. */
    private final SecureRandom sequence = new SecureRandom();
    /** Counted before a message is queued, on the thread the page calls from. */
    private final Map<String, Budget> incoming = new ConcurrentHashMap<>();

    private JsSandbox(Context context) {
        this.context = context.getApplicationContext();
        this.thread = threads.get();
        this.installs = JsInstalls.of(this.context);
        this.api = new JsApi(this.context, installs, thread, new JsApi.Out() {
            @Override
            public void reply(String id, JSONObject message) {
                if (workers.containsKey(id)) deliver(id, message);
            }

            @Override
            public void event(String id, String name, Object data) {
                send(id, name, data);
            }
        });
    }

    // ---- Called from any thread ----

    /** Runs extension {@code id}. At Spotify's start the WebView waits 3 s; a switch makes it at once. */
    static void start(Context context, String id, boolean atCoreStart) {
        synchronized (LOCK) {
            if (running == null) running = new JsSandbox(context);
            JsSandbox sandbox = running;
            sandbox.wanted.add(id);
            sandbox.thread.post(sandbox.guarded(() -> sandbox.added(id, atCoreStart)));
        }
    }

    static void stop(String id) {
        post(sandbox -> {
            sandbox.wanted.remove(id);
            return () -> sandbox.removed(id);
        });
    }

    static void menu(String id, String menuId, String uri) {
        post(sandbox -> () -> sandbox.api.menu(id, menuId, uri));
    }

    static void button(String id, String settingId) {
        post(sandbox -> () -> sandbox.api.button(id, settingId));
    }

    static void settingsChanged(String id) {
        post(sandbox -> () -> sandbox.api.settingsChanged(id));
    }

    /** Under LOCK, so the task can't reach a thread that's about to quit. */
    private static void post(Function<JsSandbox, Runnable> task) {
        synchronized (LOCK) {
            if (running != null) running.thread.post(running.guarded(task.apply(running)));
        }
    }

    private Runnable guarded(Runnable work) {
        return () -> {
            try {
                work.run();
            } catch (Throwable e) {
                Log.w("Spicetify", "A community extension task failed", e);
            }
        };
    }

    // ---- On the JS thread ----

    private void added(String id, boolean atCoreStart) {
        if (!atCoreStart) {
            crashes(0); // switching one on tries again
            notBefore = 0;
        } else if (!hasView && notBefore == 0) {
            notBefore = SystemClock.uptimeMillis() + START_AFTER_CORE_MILLIS;
        }
        reconcile();
    }

    private void removed(String id) {
        halted.remove(id);
        if (workers.remove(id) != null) evaluate("stop(" + JSONObject.quote(id) + ")");
        api.stop(id);
        synchronized (LOCK) {
            if (!wanted.isEmpty() || running != this) return;
            running = null;
        }
        // Nothing is on, so no WebView, thread or timer stays. reset() first: another stop may still be queued
        // behind this one, and it won't run.
        reset();
        thread.removeCallbacksAndMessages(null);
        crashes(0);
        if (thread.getLooper() != Looper.getMainLooper()) thread.getLooper().quitSafely();
    }

    private void reconcile() {
        List<String> ids;
        synchronized (LOCK) {
            ids = new ArrayList<>(wanted);
        }
        ids.removeAll(halted);
        if (ids.isEmpty()) return;
        if (losses >= 2) {
            tell(ids, "Stopped: the sandbox crashed twice. Restart Spotify to try again.");
            return;
        }
        if (unsandboxable) {
            tell(ids, "This phone's WebView can't sandbox extensions");
            return;
        }
        // A session from the start, so a tap before the worker is ready waits for it.
        for (String id : ids) {
            JsInstalls.Installed extension = installs.get(id);
            if (extension != null && !workers.containsKey(id)) {
                workers.put(id, new Worker());
                api.start(extension);
            }
        }
        if (!hasView) {
            long wait = notBefore - SystemClock.uptimeMillis();
            if (wait > 0) {
                thread.removeCallbacks(reconcile);
                thread.postDelayed(reconcile, wait);
            } else {
                create(ids);
            }
        } else if (probed) {
            for (Map.Entry<String, Worker> worker : new ArrayList<>(workers.entrySet())) {
                if (!worker.getValue().launched) launch(worker.getKey(), worker.getValue());
            }
        } // else the probe's answer reconciles
    }

    /** Makes the WebView, counted first in case it, or a script, takes Spotify down. */
    private void create(List<String> ids) {
        // Even when refused: an extension that keeps taking Spotify down must still go when the registry drops it.
        if (installs.checkDue()) checker.accept(context);
        int crashes = Extensions.preferences(context).getInt(CRASHES, 0);
        if (crashes >= MAX_CRASHES) {
            tell(ids, "Not started: Spotify closed 3 times while extensions started. Switch it off and on to try again.");
            return;
        }
        crashes(crashes + 1);
        hasView = true;
        began = SystemClock.uptimeMillis();
        int mine = ++generation;
        thread.postDelayed(probeTimeout, PROBE_MILLIS);
        thread.postDelayed(stable, STABLE_MILLIS);
        main.post(() -> {
            try {
                view = newWebView(mine);
                long took = SystemClock.uptimeMillis() - began;
                thread.post(() -> viewMillis = took);
            } catch (Throwable e) {
                // No WebView, or another process holds its data folder.
                Log.w("Spicetify", "Couldn't make the extension sandbox", e);
                thread.post(guarded(() -> {
                    if (mine == generation) fail("Couldn't start the sandbox: " + e);
                }));
            }
        });
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @SuppressWarnings("deprecation") // the file URL and database settings, off anyway
    private WebView newWebView(int mine) {
        WebView webView = new WebView(context);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setBlockNetworkLoads(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setDomStorageEnabled(false);
        settings.setDatabaseEnabled(false);
        settings.setGeolocationEnabled(false);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        // This view only. Never pauseTimers, setAcceptCookie or debugging, which reach Spotify's pages too.
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false);
        webView.addJavascriptInterface(new SpicetifyHost(this, mine), "SpicetifyHost");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView page, WebResourceRequest request) {
                return true; // the page never navigates
            }

            @Override
            public boolean onRenderProcessGone(WebView page, RenderProcessGoneDetail detail) {
                thread.post(guarded(() -> {
                    if (mine == generation) lost();
                }));
                return true; // otherwise Spotify dies with the renderer
            }
        });
        webView.loadDataWithBaseURL(JsScripts.BASE_URL, JsScripts.page(), "text/html", "utf-8", null);
        return webView;
    }

    /** The page's only door to Java. Its methods run while the page waits, so they only post and return. */
    public static final class SpicetifyHost {
        private final JsSandbox sandbox;
        private final int generation;

        private SpicetifyHost(JsSandbox sandbox, int generation) {
            this.sandbox = sandbox;
            this.generation = generation;
        }

        @JavascriptInterface
        public void message(String key, String json) {
            if (key == null || json == null) return;
            // Counted before it's queued, so a flood of big messages can't pile up on the JS thread.
            Budget budget = sandbox.incoming.computeIfAbsent(key, ignored -> new Budget());
            int length = json.length();
            if (!budget.take(length, MAX_IN_A_SECOND) || budget.queued.get() + length > MAX_IN_QUEUED) {
                // At the front, so what's queued isn't worked through first.
                sandbox.thread.postAtFrontOfQueue(sandbox.guarded(() -> {
                    if (generation == sandbox.generation && sandbox.workers.containsKey(key)) {
                        sandbox.halt(key, "Stopped: it sent too much at once");
                    }
                }));
                return;
            }
            budget.queued.addAndGet(length);
            sandbox.thread.post(sandbox.guarded(() -> {
                budget.queued.addAndGet(-length);
                if (generation == sandbox.generation) sandbox.message(key, json);
            }));
        }

        @JavascriptInterface
        public void failed(String key, String reason) {
            sandbox.thread.post(sandbox.guarded(() -> {
                if (generation == sandbox.generation) sandbox.failed(key, reason);
            }));
        }
    }

    private void message(String key, String json) {
        if (json.length() > 1 << 20) return;
        JSONObject message;
        try {
            Object value = new JSONTokener(json).nextValue();
            if (!(value instanceof JSONObject)) return;
            message = (JSONObject) value;
        } catch (JSONException | StackOverflowError e) {
            return;
        }
        if (JsScripts.PROBE_KEY.equals(key)) {
            probed(message);
            return;
        }
        Worker worker = workers.get(key);
        if (worker == null || !worker.launched) return;
        if (message.has("ready")) {
            if (!worker.ready) ready(key, worker);
        } else if (message.has("ack")) {
            worker.watchdog.answered(message.optInt("seq", -1));
        } else if (!worker.ready) {
            return; // a late message from the worker this one replaced
        } else if (message.has("call")) {
            api.call(key, message);
        } else if (message.has("error")) {
            status(key, "Error: " + line(message.optString("error")));
        }
    }

    private void probed(JSONObject message) {
        JSONArray open = message.optJSONArray("probe");
        if (probed || open == null) return;
        thread.removeCallbacks(probeTimeout);
        evaluate("stop(" + JSONObject.quote(JsScripts.PROBE_KEY) + ")");
        if (open.length() > 0) {
            unsandboxable = true;
            Log.w("Spicetify", "The WebView sandbox left open: " + open);
            fail("This phone's WebView can't sandbox extensions (" + line(open.toString()) + ")");
            return;
        }
        probed = true;
        thread.postDelayed(ping, PING_MILLIS);
        reconcile();
    }

    private void launch(String id, Worker worker) {
        String source;
        try {
            source = JsScripts.worker(installs.script(id));
        } catch (IOException e) {
            Log.w("Spicetify", "Couldn't read " + id, e);
            halt(id, "Couldn't read its script");
            return;
        }
        worker.launched = true;
        worker.started = SystemClock.uptimeMillis();
        evaluate("start(" + JSONObject.quote(id) + "," + JSONObject.quote(source) + ")");
    }

    private void ready(String id, Worker worker) {
        worker.ready = true;
        // The first one also paid for the WebView.
        long since = viewMillis > 0 ? began : worker.started;
        status(id, "On, started in " + (SystemClock.uptimeMillis() - since) + " ms"
                + (viewMillis > 0 ? " (WebView " + viewMillis + " ms)" : ""));
        viewMillis = 0;
        api.ready(id);
        while (!worker.waiting.isEmpty()) post(id, worker, worker.waiting.removeFirst());
    }

    /** An event to a worker. While it starts, taps wait, 20 at most; settings and state are sent once ready. */
    private void send(String id, String name, Object data) {
        Worker worker = workers.get(id);
        if (worker == null) return;
        JSONObject message;
        try {
            message = new JSONObject().put("event", name).put("data", data);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        if (worker.ready) {
            post(id, worker, message);
        } else if ("menu".equals(name) || "button".equals(name)) {
            if (worker.waiting.size() == MAX_WAITING) worker.waiting.removeFirst();
            worker.waiting.add(message);
        }
    }

    /** Sends an event or ping, which the worker answers once its handler returns. */
    private void post(String id, Worker worker, JSONObject message) {
        int seq = sequence.nextInt(Integer.MAX_VALUE);
        try {
            message.put("seq", seq);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        worker.watchdog.sent(seq, SystemClock.uptimeMillis());
        deliver(id, message);
        thread.postDelayed(guarded(this::check), ANSWER_MILLIS);
    }

    private void ping() {
        thread.postDelayed(ping, PING_MILLIS);
        if (installs.checkDue()) checker.accept(context);
        for (Map.Entry<String, Worker> worker : new ArrayList<>(workers.entrySet())) {
            if (!worker.getValue().launched) continue;
            try {
                post(worker.getKey(), worker.getValue(), new JSONObject().put("ping", true));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    private void check() {
        long now = SystemClock.uptimeMillis();
        for (Map.Entry<String, Worker> worker : new ArrayList<>(workers.entrySet())) {
            if (worker.getValue().watchdog.dead(now)) halt(worker.getKey(), "Stopped: not responding");
        }
    }

    /** The host page's news of a worker: a flood stops it, and so does a script that won't load. */
    private void failed(String key, String reason) {
        if (JsScripts.PROBE_KEY.equals(key)) {
            unsandboxable = true;
            fail("This phone's WebView can't sandbox extensions");
            return;
        }
        Worker worker = workers.get(key);
        if (worker == null || !worker.launched) return;
        if (JsScripts.FLOOD.equals(reason)) {
            halt(key, "Stopped: it sent too many messages");
        } else if (!worker.ready) {
            halt(key, "Couldn't run it: " + line(reason));
        } else {
            status(key, "Error: " + line(reason));
        }
    }

    private void halt(String id, String why) {
        workers.remove(id);
        halted.add(id);
        evaluate("stop(" + JSONObject.quote(id) + ")");
        api.stop(id);
        status(id, why);
    }

    /** A failed start: nothing runs, and switching one off and on tries again. */
    private void fail(String why) {
        List<String> ids = new ArrayList<>(workers.keySet());
        reset();
        tell(ids, why);
        crashes(0); // Spotify didn't crash
    }

    private void lost() {
        losses++;
        Log.w("Spicetify", "The extension sandbox's renderer was lost");
        List<String> ids = new ArrayList<>(workers.keySet());
        reset();
        if (losses < 2) {
            tell(ids, "The sandbox crashed; starting it again");
            thread.postDelayed(reconcile, RESTART_MILLIS);
        } else {
            tell(ids, "Stopped: the sandbox crashed twice. Restart Spotify to try again.");
        }
    }

    /** Stops every worker and the WebView, keeping what's switched on. */
    private void reset() {
        for (String id : new ArrayList<>(workers.keySet())) api.stop(id);
        workers.clear();
        thread.removeCallbacks(ping);
        thread.removeCallbacks(probeTimeout);
        thread.removeCallbacks(stable);
        destroy();
    }

    private void destroy() {
        generation++;
        hasView = false;
        probed = false;
        main.post(() -> {
            if (view != null) view.destroy();
            view = null;
        });
    }

    @SuppressLint("ApplySharedPref") // on disk before what might crash Spotify
    private void crashes(int count) {
        Extensions.preferences(context).edit().putInt(CRASHES, count).commit();
    }

    private void deliver(String id, JSONObject message) {
        // JSONObject quotes every string, so nothing fetched or stored can run in the page. The two characters
        // older engines read as line ends are escaped too.
        String object = message.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        String script = "deliver(" + JSONObject.quote(id) + "," + object + ")";
        Worker worker = workers.get(id);
        if (worker == null) return;
        // A script can ask for a big stored value over and over, faster than the main thread hands it on.
        int length = script.length();
        if (!worker.sent.take(length, MAX_OUT_A_SECOND) || worker.sent.queued.get() > MAX_OUT_QUEUED) {
            halt(id, "Stopped: it asked for too much at once");
            return;
        }
        worker.sent.queued.addAndGet(length);
        main.post(() -> worker.sent.queued.addAndGet(-length));
        evaluate(script);
    }

    private void evaluate(String script) {
        main.post(() -> {
            if (view == null) return;
            try {
                evaluator.accept(view, script);
            } catch (Throwable e) {
                Log.w("Spicetify", "Couldn't reach the extension sandbox", e);
            }
        });
    }

    /** An outside script's words as one short status line. */
    private static String line(String text) {
        String line = text == null ? "" : JsManifest.oneLine(text);
        return line.length() > 200 ? line.substring(0, 200) : line;
    }

    private static void status(String id, String line) {
        Extensions.status(JsApi.portId(id), line);
    }

    private static void tell(List<String> ids, String line) {
        for (String id : ids) status(id, line);
    }

    /** A new "Spicetify JS" thread, where nothing a task throws can end Spotify. */
    private static Handler thread() {
        HandlerThread thread = new HandlerThread("Spicetify JS");
        thread.start();
        return new Handler(thread.getLooper()) {
            @Override
            public void dispatchMessage(Message message) {
                try {
                    super.dispatchMessage(message);
                } catch (Throwable e) {
                    Log.w("Spicetify", "A community extension task failed", e);
                }
            }
        };
    }

    /** For tests: the WebView, if there is one. */
    static WebView webView() {
        synchronized (LOCK) {
            return running == null ? null : running.view;
        }
    }

    /** For tests: as after a restart of Spotify. */
    static void forget() {
        synchronized (LOCK) {
            if (running != null) running.thread.removeCallbacksAndMessages(null);
            running = null;
            losses = 0;
            unsandboxable = false;
        }
    }
}
