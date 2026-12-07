package app.spicetify.extension.spotify.extensions;

import android.content.Context;
import android.util.Log;
import app.spicetify.extension.spotify.settings.Marketplace;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The community extensions on this phone, under {@code files/spicetify_js}: {@code registry.json} (the
 * cached registry, the listed manifests and when it was fetched) and one folder per installed extension
 * with its manifest, script, state (source, grant, settings), storage and pending update.
 * <p>
 * Writes go to a temporary file and are renamed. Methods lock this; downloads happen outside it.
 */
public final class JsInstalls {
    static final String REGISTRY_URL =
            "https://raw.githubusercontent.com/spicetify/morphe-patches/refs/heads/main/registry/extensions.json";
    private static final String MANIFEST = "spicetify-android.json";
    private static final int MAX_STORAGE_BYTES = 5 * 1024 * 1024;
    private static final long CHECK_EVERY_MILLIS = TimeUnit.HOURS.toMillis(6);

    /** Replaceable by tests and the development app's checks. */
    static String registryUrl = REGISTRY_URL;
    static Fetcher fetcher = Marketplace::download;
    static LongSupplier clock = System::currentTimeMillis;
    private static JsInstalls shared;

    interface Fetcher {
        byte[] get(String url, int maxBytes) throws IOException;
    }

    /** An installed extension. */
    public static final class Installed {
        public final JsManifest.Source source;
        public final JsManifest manifest;
        /** What the user turned on; calls are checked against this, never the manifest. */
        public final JsManifest.Grant grant;
        private final JSONObject settings;
        /** What the user approved for the pending update, or null. */
        private JsManifest.Grant approved;
        /** A downloaded update waiting for the next start, or null. */
        private JsManifest pending;

        private Installed(JsManifest.Source source, JsManifest manifest, JsManifest.Grant grant, JSONObject settings) {
            this.source = source;
            this.manifest = manifest;
            this.grant = grant;
            this.settings = settings;
        }
    }

    /** A manifest and script fetched together and checked, not yet installed. */
    public static final class Bundle {
        public final JsManifest.Source source;
        public final JsManifest manifest;
        private final byte[] manifestBytes;
        private final byte[] script;

        private Bundle(JsManifest.Source source, JsManifest manifest, byte[] manifestBytes, byte[] script) {
            this.source = source;
            this.manifest = manifest;
            this.manifestBytes = manifestBytes;
            this.script = script;
        }
    }

    /** A listed extension; its manifest is null when it needs a newer Spicetify. */
    public static final class Listing {
        public final JsManifest.Source source;
        public final JsManifest manifest;

        private Listing(JsManifest.Source source, JsManifest manifest) {
            this.source = source;
            this.manifest = manifest;
        }
    }

    /** One extension's storage: values with the bytes each takes. */
    private static final class Store {
        final Map<String, Object> values = new LinkedHashMap<>();
        final Map<String, Integer> sizes = new HashMap<>();
        long size;
        boolean dirty;
    }

    /** Lines about extensions removed from the registry, which Spicetify settings shows. */
    public final List<String> notices = new CopyOnWriteArrayList<>();
    private final File root;
    private final Map<String, Installed> installed = new TreeMap<>();
    private final Map<String, Store> stores = new HashMap<>();
    /** When a check was last tried, so a failing one isn't tried again right away. */
    private long attempted;

    private JsInstalls(File root) {
        this.root = root;
        load();
    }

    /** The one instance for {@code context}'s files, loaded from disk the first time. */
    public static synchronized JsInstalls of(Context context) {
        File root = new File(context.getFilesDir(), "spicetify_js");
        if (shared == null || !shared.root.equals(root)) shared = new JsInstalls(root);
        return shared;
    }

    /** Forgets the instance, so the next {@link #of} reads the files again, as a restart does. */
    static synchronized void forget() {
        shared = null;
    }

    public synchronized List<Installed> installed() {
        return new ArrayList<>(installed.values());
    }

    public synchronized Installed get(String id) {
        return installed.get(id);
    }

    /** Fetches and checks {@code source}'s manifest and script. Blocks on the network. */
    public static Bundle download(JsManifest.Source source) throws IOException {
        byte[] manifestBytes = fetcher.get(source.url(MANIFEST), JsManifest.MAX_MANIFEST_BYTES);
        JsManifest manifest = JsManifest.parse(manifestBytes);
        byte[] script = fetcher.get(source.url(manifest.script), JsManifest.MAX_SCRIPT_BYTES);
        JsManifest.utf8(script);
        return new Bundle(source, manifest, manifestBytes, script);
    }

    /** Installs {@code bundle} with what it asks for, which the user just turned on. */
    public synchronized Installed install(Bundle bundle) throws IOException {
        String id = bundle.source.id;
        Installed previous = installed.get(id);
        boolean same = previous != null && previous.source.sameFiles(bundle.source);
        File dir = dir(id);
        // An unlisted extension from somewhere else starts empty: the test slot isn't one extension.
        if (JsManifest.TEST.equals(id) && !same) {
            delete(dir);
            stores.remove(id);
        }
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Couldn't create " + dir);
        new File(dir, "manifest.json.pending").delete();
        new File(dir, "script.js.pending").delete();
        write(new File(dir, "script.js"), bundle.script);
        write(new File(dir, "manifest.json"), bundle.manifestBytes);
        Installed result = new Installed(bundle.source, bundle.manifest, JsManifest.Grant.of(bundle.manifest),
                same ? previous.settings : new JSONObject());
        save(result); // last, since it marks the folder installed
        installed.put(id, result);
        return result;
    }

    synchronized byte[] script(String id) throws IOException {
        return read(new File(dir(id), "script.js"));
    }

    /** Deletes the code and grant of {@code id}; what it stored stays on the phone. */
    synchronized void remove(String id) {
        installed.remove(id);
        // state.json first: without it the folder isn't installed, whatever else a crash leaves behind.
        for (String name : new String[] {"state.json", "manifest.json", "script.js", "manifest.json.pending",
                "script.js.pending"}) {
            new File(dir(id), name).delete();
        }
    }

    // ---- Updates ----

    /** Whether a downloaded update asks for more than the user turned on. */
    public synchronized boolean needsApproval(Installed extension) {
        return extension.pending != null && !extension.grant.covers(extension.pending)
                && (extension.approved == null || !extension.approved.covers(extension.pending));
    }

    /** The update that waits for approval, or null. */
    public synchronized JsManifest pending(Installed extension) {
        return needsApproval(extension) ? extension.pending : null;
    }

    /** The user allows what the pending update asks for; it applies at the next start. */
    public synchronized void approve(Installed extension) throws IOException {
        if (extension.pending == null || installed.get(extension.source.id) != extension) return;
        extension.approved = JsManifest.Grant.of(extension.pending);
        save(extension);
    }

    /** Saves {@code update} to apply at the next start, or forgets a pending one when nothing changed. */
    synchronized void offer(Installed extension, Bundle update) throws IOException {
        if (installed.get(extension.source.id) != extension) return;
        File dir = dir(extension.source.id);
        new File(dir, "manifest.json.pending").delete();
        extension.pending = null;
        if (Arrays.equals(update.manifestBytes, read(new File(dir, "manifest.json")))
                && Arrays.equals(update.script, read(new File(dir, "script.js")))) {
            new File(dir, "script.js.pending").delete();
            return;
        }
        // The manifest last: only with it is the update complete.
        write(new File(dir, "script.js.pending"), update.script);
        write(new File(dir, "manifest.json.pending"), update.manifestBytes);
        extension.pending = update.manifest;
    }

    // ---- The registry ----

    /** Whether a check is due: none tried, and none succeeded, for 6 hours. */
    synchronized boolean checkDue() {
        return clock.getAsLong() - Math.max(attempted, cache().optLong("fetchedAt")) >= CHECK_EVERY_MILLIS;
    }

    /**
     * Fetches the registry, caches it and removes every installed extension it no longer lists as it was,
     * which it returns. Only a version 1 registry counts, so a failed fetch changes and revokes nothing.
     * Blocks on the network.
     */
    List<Installed> checkRegistry() throws IOException {
        synchronized (this) {
            attempted = clock.getAsLong();
        }
        Map<String, JsManifest.Source> registry = JsManifest.registry(
                fetcher.get(registryUrl, JsManifest.MAX_REGISTRY_BYTES));
        synchronized (this) {
            try {
                JSONArray entries = new JSONArray();
                for (JsManifest.Source source : registry.values()) entries.put(source.toJson());
                JSONObject manifests = cache().optJSONObject("manifests");
                JSONObject kept = new JSONObject();
                for (Iterator<String> ids = manifests == null ? Collections.<String>emptyIterator() : manifests.keys();
                        ids.hasNext(); ) {
                    String id = ids.next();
                    if (registry.containsKey(id)) kept.put(id, manifests.get(id));
                }
                saveCache(new JSONObject().put("fetchedAt", clock.getAsLong()).put("entries", entries)
                        .put("manifests", kept));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            return revoke(registry);
        }
    }

    /** Removes what the cached registry revokes, for a start with no network. */
    synchronized List<Installed> revokeFromCache() {
        Map<String, JsManifest.Source> registry = cachedRegistry();
        return registry == null ? new ArrayList<>() : revoke(registry);
    }

    private List<Installed> revoke(Map<String, JsManifest.Source> registry) {
        List<Installed> revoked = new ArrayList<>();
        for (Installed extension : installed()) {
            JsManifest.Source listed = registry.get(extension.source.id);
            if (JsManifest.TEST.equals(extension.source.id)) continue;
            if (listed != null && listed.sameFiles(extension.source)) continue;
            remove(extension.source.id);
            revoked.add(extension);
        }
        return revoked;
    }

    /** Fetches each installed extension of {@code ids} again; a valid change waits for the next start. */
    void update(List<String> ids) {
        for (String id : ids) {
            Installed extension = get(id);
            if (extension == null || JsManifest.TEST.equals(id)) continue;
            try {
                offer(extension, download(extension.source));
            } catch (IOException e) {
                Log.w("Spicetify", "Couldn't check " + id + " for an update", e);
            }
        }
    }

    /** The listed extensions as last fetched. */
    public synchronized List<Listing> listings() {
        List<Listing> listings = new ArrayList<>();
        Map<String, JsManifest.Source> registry = cachedRegistry();
        JSONObject manifests = cache().optJSONObject("manifests");
        if (registry == null || manifests == null) return listings;
        for (JsManifest.Source source : registry.values()) {
            String text = manifests.optString(source.id, null);
            if (text == null) continue;
            try {
                listings.add(new Listing(source, JsManifest.parse(text.getBytes(StandardCharsets.UTF_8))));
            } catch (JsManifest.Refused refused) {
                if (refused.newer) listings.add(new Listing(source, null));
            }
        }
        return listings;
    }

    /** Fetches every listed manifest, several at once on {@code pool}, then answers {@link #listings}. */
    public List<Listing> fetchListings(Executor pool) throws InterruptedException {
        Map<String, JsManifest.Source> registry;
        synchronized (this) {
            registry = cachedRegistry();
        }
        if (registry == null) return listings();
        Map<String, String> fetched = new ConcurrentHashMap<>();
        CountDownLatch left = new CountDownLatch(registry.size());
        for (JsManifest.Source source : registry.values()) {
            pool.execute(() -> {
                try {
                    fetched.put(source.id, JsManifest.utf8(
                            fetcher.get(source.url(MANIFEST), JsManifest.MAX_MANIFEST_BYTES)));
                } catch (Throwable e) {
                    // Keeps what was cached for it; anything escaping a pool thread would end Spotify.
                    Log.w("Spicetify", "Couldn't read " + source.id + "'s manifest", e);
                } finally {
                    left.countDown();
                }
            });
        }
        left.await(30, TimeUnit.SECONDS);
        synchronized (this) {
            try {
                JSONObject cache = cache();
                JSONObject manifests = cache.optJSONObject("manifests");
                if (manifests == null) cache.put("manifests", manifests = new JSONObject());
                for (Map.Entry<String, String> manifest : fetched.entrySet()) {
                    manifests.put(manifest.getKey(), manifest.getValue());
                }
                saveCache(cache);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return listings();
    }

    // ---- Settings and storage ----

    /** What the settings event carries: each toggle's and text setting's value, or its default. */
    synchronized JSONObject settings(Installed extension) {
        JSONObject values = new JSONObject();
        try {
            for (JsManifest.Setting setting : extension.manifest.settings) {
                if (setting.fallback == null) continue;
                Object saved = extension.settings.opt(setting.id);
                boolean fits = setting.fallback instanceof Boolean ? saved instanceof Boolean : saved instanceof String;
                values.put(setting.id, fits ? saved : setting.fallback);
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return values;
    }

    synchronized void setSetting(Installed extension, String id, Object value) throws IOException {
        try {
            extension.settings.put(id, value);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        if (installed.get(extension.source.id) == extension) save(extension);
    }

    /** What {@code id} stored under {@code key}, or null. */
    synchronized Object stored(String id, String key) {
        return store(id).values.get(key);
    }

    /** Stores {@code value} under {@code key}, or removes it when null. {@link #flush} writes it to disk. */
    synchronized void store(String id, String key, Object value) throws IOException {
        Store store = store(id);
        int old = store.sizes.containsKey(key) ? store.sizes.get(key) : 0;
        if (value == null || value == JSONObject.NULL) {
            store.values.remove(key);
            store.sizes.remove(key);
            store.size -= old;
        } else {
            int size = size(key, value);
            if (store.size - old + size > MAX_STORAGE_BYTES) throw new IOException("Its storage is full (5 MiB)");
            store.values.put(key, value);
            store.sizes.put(key, size);
            store.size += size - old;
        }
        store.dirty = true;
    }

    /** Writes {@code id}'s storage if it changed. */
    synchronized void flush(String id) {
        Store store = stores.get(id);
        if (store == null || !store.dirty) return;
        try {
            JSONObject data = new JSONObject();
            for (Map.Entry<String, Object> value : store.values.entrySet()) data.put(value.getKey(), value.getValue());
            File dir = dir(id);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Couldn't create " + dir);
            write(new File(dir, "data.json"), data.toString().getBytes(StandardCharsets.UTF_8));
            store.dirty = false;
        } catch (IOException | JSONException e) {
            Log.w("Spicetify", "Couldn't save what " + id + " stored", e);
        }
    }

    private Store store(String id) {
        Store store = stores.get(id);
        if (store != null) return store;
        store = new Store();
        File data = new File(dir(id), "data.json");
        if (data.isFile()) {
            try {
                JSONObject saved = new JSONObject(new String(read(data), StandardCharsets.UTF_8));
                for (Iterator<String> keys = saved.keys(); keys.hasNext(); ) {
                    String key = keys.next();
                    int size = size(key, saved.get(key));
                    store.values.put(key, saved.get(key));
                    store.sizes.put(key, size);
                    store.size += size;
                }
            } catch (IOException | JSONException e) {
                Log.w("Spicetify", "Couldn't read what " + id + " stored", e);
            }
        }
        stores.put(id, store);
        return store;
    }

    /** The bytes {@code key} and its value take in data.json, about. */
    private static int size(String key, Object value) throws IOException {
        try {
            return new JSONObject().put(key, value).toString().getBytes(StandardCharsets.UTF_8).length;
        } catch (JSONException | StackOverflowError e) {
            throw new IOException("That value can't be stored");
        }
    }

    // ---- Files ----

    /** Reads what's installed, applying updates that need nothing new, and drops the last run's test. */
    private void load() {
        delete(dir(JsManifest.TEST));
        File[] folders = root.listFiles(File::isDirectory);
        if (folders == null) return;
        for (File dir : folders) {
            if (!new File(dir, "state.json").isFile()) continue; // removed: only its storage is left
            try {
                load(dir);
            } catch (IOException | JSONException | RuntimeException e) {
                Log.w("Spicetify", "Couldn't load the extension in " + dir.getName(), e);
            }
        }
    }

    private void load(File dir) throws IOException, JSONException {
        JSONObject state = new JSONObject(new String(read(new File(dir, "state.json")), StandardCharsets.UTF_8));
        JsManifest.Source source = JsManifest.Source.of(state);
        if (source == null || !source.id.equals(dir.getName())) throw new IOException("state.json names no source");
        JsManifest.Grant grant = JsManifest.Grant.fromJson(state.getJSONObject("grant"));
        JSONObject approvedJson = state.optJSONObject("approved");
        JsManifest.Grant approved = approvedJson == null ? null : JsManifest.Grant.fromJson(approvedJson);
        JSONObject settings = state.optJSONObject("settings");
        JsManifest pending = null;
        File pendingManifest = new File(dir, "manifest.json.pending");
        if (pendingManifest.isFile()) {
            try {
                pending = JsManifest.parse(read(pendingManifest));
            } catch (JsManifest.Refused e) {
                Log.w("Spicetify", "A pending update of " + source.id + " can't be read", e);
            }
        }
        boolean apply = pending != null && (grant.covers(pending) || approved != null && approved.covers(pending));
        if (apply) {
            File pendingScript = new File(dir, "script.js.pending");
            // Already renamed when a crash came between the two renames.
            if (pendingScript.isFile()) rename(pendingScript, new File(dir, "script.js"));
            rename(pendingManifest, new File(dir, "manifest.json"));
            if (!grant.covers(pending)) grant = approved;
        }
        Installed extension = new Installed(source, JsManifest.parse(read(new File(dir, "manifest.json"))), grant,
                settings == null ? new JSONObject() : settings);
        if (apply) {
            save(extension);
        } else {
            extension.pending = pending;
            extension.approved = approved;
        }
        installed.put(source.id, extension);
    }

    private void save(Installed extension) throws IOException {
        try {
            JSONObject state = extension.source.toJson().put("grant", extension.grant.toJson())
                    .put("settings", extension.settings);
            if (extension.approved != null) state.put("approved", extension.approved.toJson());
            write(new File(dir(extension.source.id), "state.json"), state.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private JSONObject cache() {
        File file = new File(root, "registry.json");
        if (!file.isFile()) return new JSONObject();
        try {
            return new JSONObject(new String(read(file), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            Log.w("Spicetify", "Couldn't read the cached registry", e);
            return new JSONObject();
        }
    }

    /** The cached registry's entries, or null before one was ever fetched. */
    private Map<String, JsManifest.Source> cachedRegistry() {
        JSONArray entries = cache().optJSONArray("entries");
        if (entries == null) return null;
        Map<String, JsManifest.Source> registry = new LinkedHashMap<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            JsManifest.Source source = entry == null ? null : JsManifest.Source.of(entry);
            if (source != null) registry.put(source.id, source);
        }
        return registry;
    }

    private void saveCache(JSONObject cache) {
        try {
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Couldn't create " + root);
            write(new File(root, "registry.json"), cache.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w("Spicetify", "Couldn't cache the registry", e);
        }
    }

    private File dir(String id) {
        return new File(root, id);
    }

    private static byte[] read(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int read; (read = input.read(buffer)) > 0; ) output.write(buffer, 0, read);
            return output.toByteArray();
        }
    }

    private static void write(File file, byte[] bytes) throws IOException {
        File temporary = new File(file.getPath() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(bytes);
        }
        rename(temporary, file);
    }

    private static void rename(File from, File to) throws IOException {
        if (!from.renameTo(to)) throw new IOException("Couldn't replace " + to);
    }

    /** Deletes a folder of files. */
    private static void delete(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) file.delete();
        dir.delete();
    }
}
