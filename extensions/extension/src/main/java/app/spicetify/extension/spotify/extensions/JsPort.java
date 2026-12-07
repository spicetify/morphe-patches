package app.spicetify.extension.spotify.extensions;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.Toast;
import app.spicetify.extension.spotify.settings.PatchSettings;
import app.spicetify.extension.spotify.settings.SpotifySheet;
import app.spicetify.extension.spotify.settings.SpotifyStyle;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * A community extension as a {@link Port}: its switch runs it in {@link JsSandbox}, its menu items join
 * the Spicetify menu sheet under its name, and its settings sheet says what it can do. The static half
 * is the community extensions' life: loading them, checking the registry and revoking.
 */
public final class JsPort extends Port {
    /** One check at a time, on a thread of its own that ends when idle. */
    private static final ThreadPoolExecutor CHECKS = pool();

    private final String registryId;
    private final JsManifest manifest;

    private JsPort(JsInstalls.Installed extension) {
        super(JsApi.portId(extension.source.id), null, extension.source.label(extension.manifest.name),
                extension.manifest.description);
        registryId = extension.source.id;
        manifest = extension.manifest;
    }

    /** Whether this phone can run community extensions: Android 8 or later. */
    public static boolean supported() {
        return Build.VERSION.SDK_INT >= 26;
    }

    public static String portId(String registryId) {
        return JsApi.portId(registryId);
    }

    /** Adds a port per installed extension, after dropping what the cached registry no longer lists. */
    static void load(Context context) {
        Context app = context.getApplicationContext();
        JsSandbox.checker = ignored -> CHECKS.execute(() -> check(app));
        JsInstalls installs = JsInstalls.of(app);
        for (JsInstalls.Installed gone : installs.revokeFromCache()) revoked(app, gone);
        for (JsInstalls.Installed extension : installs.installed()) Extensions.add(() -> new JsPort(extension));
    }

    /** Lists and switches on a newly installed extension, replacing one of the same id. */
    public static void turnOn(Context context, JsInstalls.Installed extension) {
        Extensions.load(context);
        Extensions.add(() -> new JsPort(extension));
        JsSandbox.stop(extension.source.id); // a replaced one must not keep running the old code
        Extensions.setOn(context, portId(extension.source.id), true);
    }

    /**
     * Fetches the registry, removing what left it, then fetches each extension that's on for an update, which
     * waits for the next start. Blocks on the network; never throws.
     */
    public static void check(Context context) {
        try {
            JsInstalls installs = JsInstalls.of(context);
            try {
                for (JsInstalls.Installed gone : installs.checkRegistry()) revoked(context, gone);
            } catch (IOException e) {
                Log.w("Spicetify", "Couldn't fetch the extension registry", e);
            }
            List<String> on = new ArrayList<>();
            for (JsInstalls.Installed extension : installs.installed()) {
                if (Extensions.isOn(context, portId(extension.source.id))) on.add(extension.source.id);
            }
            installs.update(on);
        } catch (Throwable e) {
            Log.w("Spicetify", "Couldn't check the community extensions", e);
        }
    }

    /** One gone from the registry: stopped, switched off and said. Its code and grant are already deleted. */
    private static void revoked(Context context, JsInstalls.Installed gone) {
        String id = portId(gone.source.id);
        Extensions.setOn(context, id, false);
        String line = gone.source.label(gone.manifest.name)
                + " left the registry, so it's off and removed. What it stored stays on this phone.";
        Extensions.status(id, line);
        JsInstalls.of(context).notices.add(line);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Toast.makeText(context, line, Toast.LENGTH_LONG).show();
            } catch (Throwable e) {
                Log.w("Spicetify", "Couldn't show a Toast", e);
            }
        });
    }

    /** What a grant allows, in words, one row each; {@code menus} when it also adds menu items. */
    public static void permissionRows(LinearLayout rows, JsManifest.Grant grant, boolean menus) {
        int before = rows.getChildCount();
        if (grant.permissions.contains(JsManifest.PLAYER_READ)) {
            SpotifyStyle.infoRow(rows, "See what you're playing", null);
        }
        if (grant.permissions.contains(JsManifest.PLAYER_CONTROL)) {
            SpotifyStyle.infoRow(rows, "Skip songs, and play music when you tap its items", null);
        }
        if (grant.permissions.contains(JsManifest.LIBRARY_READ)) {
            SpotifyStyle.infoRow(rows, "Read your playlists, albums and Liked Songs", null);
        }
        for (String host : grant.hosts) SpotifyStyle.infoRow(rows, "Connect to " + host, null);
        if (menus) SpotifyStyle.infoRow(rows, "Add items to song, artist or playlist menus", null);
        if (!grant.hosts.isEmpty()) SpotifyStyle.infoRow(rows, "It can send what it sees to these sites.", null);
        if (rows.getChildCount() == before) SpotifyStyle.infoRow(rows, "Nothing that needs your permission", null);
    }

    @Override
    void onSwitch(Context context, boolean on) {
        if (!on) {
            JsSandbox.stop(registryId);
        } else if (!supported()) {
            Extensions.status(id, "Needs Android 8 or later");
        } else if (JsInstalls.of(context).get(registryId) == null) {
            Extensions.preferences(context).edit().putBoolean(id, false).apply();
            Extensions.status(id, "It left the registry. Turn it on again from the Marketplace.");
        } else {
            // The bridge thread calls this each time Spotify's core starts; a switch comes on the UI thread.
            JsSandbox.start(context, registryId, Looper.myLooper() != Looper.getMainLooper());
        }
    }

    @Override
    List<Action> trackActions(String uri) {
        return actions("track", uri);
    }

    @Override
    List<Action> artistActions(String uri) {
        return actions("artist", uri);
    }

    @Override
    List<Action> playlistActions(String uri) {
        return actions("playlist", uri);
    }

    /** The manifest's items for a menu, each with the extension's name and owner under it. */
    private List<Action> actions(String kind, String uri) {
        List<Action> actions = new ArrayList<>();
        if (JsApi.clean(uri) == null) return actions;
        for (JsManifest.Menu menu : manifest.menus) {
            if (menu.on.contains(kind)) {
                actions.add(new Action(menu.title, title, activity -> JsSandbox.menu(registryId, menu.id, uri)));
            }
        }
        return actions;
    }

    @Override
    void settingsRows(LinearLayout rows, LinearLayout whileOn) {
        Context context = rows.getContext();
        JsInstalls installs = JsInstalls.of(context);
        JsInstalls.Installed extension = installs.get(registryId);
        if (extension == null) {
            SpotifyStyle.infoRow(rows, "It left the registry", "What it stored stays on this phone.");
            return;
        }
        SpotifyStyle.infoRow(rows, "By " + extension.source.owner() + ". Never type your password here.", null);
        if (installs.pending(extension) != null) {
            LinearLayout holder = SpotifyStyle.column(context);
            rows.addView(holder);
            reviewRow(holder, installs, extension);
        }
        JSONObject values = installs.settings(extension);
        for (JsManifest.Setting setting : extension.manifest.settings) {
            if ("toggle".equals(setting.type)) {
                SpotifyStyle.toggleRow(rows, setting.title, setting.description, values.optBoolean(setting.id),
                        (button, checked) -> Skips.tap(id, () -> save(installs, extension, setting.id, checked)));
            } else if ("text".equals(setting.type)) {
                // The sheet that edits it names the extension too, so its title can't pass for Spotify's.
                String takes = "For " + title + ". "
                        + (setting.description == null ? "" : setting.description + " ")
                        + "Never type your password here.";
                Skips.valueRow(rows, id, setting.title, takes, InputType.TYPE_CLASS_TEXT,
                        () -> installs.settings(extension).optString(setting.id), text -> {
                            if (text.length() > 2000) return false;
                            save(installs, extension, setting.id, text);
                            return true;
                        });
            } else {
                SpotifyStyle.actionRow(whileOn, setting.title, setting.description,
                        view -> JsSandbox.button(registryId, setting.id));
            }
        }
        SpotifyStyle.actionRow(rows, "What it can do", "Version " + extension.manifest.version, view -> Skips.tap(id, () -> {
            LinearLayout list = SpotifyStyle.column(context);
            permissionRows(list, extension.grant, extension.manifest.hasMenus());
            new SpotifySheet(context, title, null).scrolling(list).secondary("Close").show();
        }));
    }

    /** "Review update", which shows what the new version asks for; approving it applies at the next start. */
    private void reviewRow(LinearLayout holder, JsInstalls installs, JsInstalls.Installed extension) {
        Context context = holder.getContext();
        JsManifest update = installs.pending(extension);
        if (update == null) return;
        SpotifyStyle.actionRow(holder, "Review update", "Version " + update.version + " asks for more",
                view -> Skips.tap(id, () -> {
                    LinearLayout list = SpotifyStyle.column(context);
                    permissionRows(list, JsManifest.Grant.of(update), update.hasMenus());
                    new SpotifySheet(context, "Update " + title + "?", "It asks for:")
                            .scrolling(list)
                            .primary("Update", () -> {
                                Skips.tap(id, () -> {
                                    try {
                                        installs.approve(extension, update);
                                    } catch (IOException e) {
                                        throw new IllegalStateException(e);
                                    }
                                    PatchSettings.markRestartRequired();
                                    holder.removeAllViews();
                                    SpotifyStyle.infoRow(holder, "Updates when Spotify restarts", null);
                                });
                                return true;
                            })
                            .secondary("Cancel")
                            .show();
                }));
    }

    private void save(JsInstalls installs, JsInstalls.Installed extension, String setting, Object value) {
        try {
            installs.setSetting(extension, setting, value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        JsSandbox.settingsChanged(registryId);
    }

    private static ThreadPoolExecutor pool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "Spicetify extension check");
            thread.setDaemon(true);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
}
