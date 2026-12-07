package app.spicetify.extension.spotify.extensions;

import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;
import java.io.FileNotFoundException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Fakes GitHub and the sandbox's JavaScript for tests outside this package, such as the settings pages'. */
public final class JsFakes {
    private static final Map<String, byte[]> FILES = new HashMap<>();
    private static JsInstalls.Fetcher fetcher;
    private static Supplier<Handler> threads;
    private static BiConsumer<WebView, String> evaluator;

    private JsFakes() {}

    public static void install() {
        FILES.clear();
        fetcher = JsInstalls.fetcher;
        threads = JsSandbox.threads;
        evaluator = JsSandbox.evaluator;
        JsInstalls.fetcher = (url, max) -> {
            byte[] body = FILES.get(url);
            if (body == null) throw new FileNotFoundException(url);
            return body;
        };
        JsSandbox.threads = () -> new Handler(Looper.getMainLooper());
        JsSandbox.evaluator = (view, script) -> {};
        JsInstalls.forget();
        JsSandbox.forget();
    }

    public static void restore() {
        Extensions.PORTS.removeIf(port -> port.id.startsWith("js:"));
        JsSandbox.forget();
        JsInstalls.forget();
        JsInstalls.fetcher = fetcher;
        JsSandbox.threads = threads;
        JsSandbox.evaluator = evaluator;
    }

    /** Serves {@code manifest} and an empty script from the root of {@code repo}'s main branch. */
    public static void publish(String repo, JSONObject manifest) throws Exception {
        String raw = "https://raw.githubusercontent.com/" + repo + "/refs/heads/main/";
        FILES.put(raw + "spicetify-android.json", manifest.toString().getBytes("UTF-8"));
        FILES.put(raw + manifest.getString("script"), "//".getBytes("UTF-8"));
    }

    /** Serves a registry listing each {@code id} at {@code repo}. */
    public static void list(String... idThenRepo) throws Exception {
        JSONObject[] entries = new JSONObject[idThenRepo.length / 2];
        for (int i = 0; i < entries.length; i++) {
            entries[i] = new JSONObject().put("id", idThenRepo[2 * i]).put("repo", idThenRepo[2 * i + 1])
                    .put("branch", "main");
        }
        FILES.put(JsInstalls.REGISTRY_URL, new JSONObject().put("version", 1)
                .put("extensions", new JSONArray(Arrays.asList(entries))).toString().getBytes("UTF-8"));
    }

    /** A manifest for an extension called {@code name}. */
    public static JSONObject manifest(String name) throws Exception {
        return JsManifestTest.manifest().put("name", name);
    }
}
