package app.spicetify.extension.spotify.extensions;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.Toast;
import app.spicetify.extension.spotify.settings.SpotifySheet;
import app.spicetify.extension.spotify.settings.SpotifyStyle;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What a community extension's calls do, and the rules they follow: permissions from its saved grant,
 * calls only after a tap and with Spotify on screen, no player calls during ads, rate limits, and only item
 * URIs crossing. A script
 * can post anything its prelude can, so every rule is enforced here.
 * <p>
 * Everything runs on the thread of the handler it's given, the sandbox's "Spicetify JS" thread; bridge
 * callbacks, network answers and the main thread post back to it. Each call gets exactly one reply.
 */
final class JsApi {
    /** Where replies and events go. */
    interface Out {
        /** {@code {reply, ok}} or {@code {reply, error}}. */
        void reply(String id, JSONObject message);

        void event(String id, String name, Object data);
    }

    static final int MAX_IN_FLIGHT = 8;
    static final long TIMEOUT_MILLIS = 90_000;
    private static final long TAP_MILLIS = 10 * 60_000;
    private static final long TOAST_MILLIS = 3_000;
    private static final int FETCHES_A_MINUTE = 60;
    private static final int MAX_ORDER = 10_000;
    private static final long FLUSH_MILLIS = 1_000;

    // A local file's parts are URL encoded, so /, ? and # would only reach a context:// or link address.
    private static final Pattern ITEM = Pattern.compile("spotify:(track|album|artist|playlist|show|episode|chapter"
            + "|podcast-chapter|clip):[0-9A-Za-z]{1,64}|spotify:local:[^:\\s/?#]*:[^:\\s/?#]*:[^:\\s/?#]*:[0-9]{1,10}");
    private static final Pattern USER_PLAYLIST = Pattern.compile("spotify:user:[^:]+:playlist:([0-9A-Za-z]{1,64})");
    private static final Pattern PLAYABLE = Pattern.compile(
            "spotify:(track|local|episode|chapter|podcast-chapter|clip):.*");

    /** What one tap allows once each. */
    private enum Use { SHEET, OPEN, COPY, PLAY }

    private static final class Session {
        final String id;
        /** What this session runs; a reinstall under the same id makes another. */
        final JsInstalls.Installed extension;
        /** "Name (by owner)", as the user sees it. */
        final String name;
        final JsManifest.Grant grant;
        final TrashBin.Guard guard = new TrashBin.Guard();
        final ArrayDeque<Long> fetches = new ArrayDeque<>();
        /** Requests waiting for the one that's running. */
        final ArrayDeque<Runnable> requests = new ArrayDeque<>();
        boolean fetching;
        final EnumSet<Use> uses = EnumSet.noneOf(Use.class);
        long tapUntil;
        long toastAfter;
        int inFlight;
        boolean sheetOpen;
        boolean flushDue;
        /** The sheet showing, on the main thread only. */
        Dialog sheet;
        volatile boolean stopped;

        Session(JsInstalls.Installed extension) {
            this.id = extension.source.id;
            this.extension = extension;
            this.name = extension.source.label(extension.manifest.name);
            this.grant = extension.grant;
        }
    }

    /** A call's one reply. */
    private final class Reply {
        private final Session session;
        private final String method;
        private final long number;
        private final Runnable timeout;
        private volatile boolean done;

        Reply(Session session, String method, long number) {
            this.session = session;
            this.method = method;
            this.number = number;
            this.timeout = () -> error("Spotify didn't answer in time");
        }

        void ok(Object value) {
            try {
                send(new JSONObject().put("reply", number).put("ok", value == null ? JSONObject.NULL : value));
            } catch (JSONException e) {
                error(String.valueOf(e));
            }
        }

        void error(String why) {
            try {
                send(new JSONObject().put("reply", number).put("error", method + ": " + why));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        private void send(JSONObject message) {
            if (done) return;
            done = true;
            thread.removeCallbacks(timeout);
            if (sessions.get(session.id) != session) return;
            session.inFlight--;
            out.reply(session.id, message);
        }
    }

    private final Context context;
    private final JsInstalls installs;
    private final Handler thread;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Out out;
    private final Map<String, Session> sessions = new HashMap<>();
    private final PlayerBridge.StateListener listener;
    private boolean listening;

    JsApi(Context context, JsInstalls installs, Handler thread, Out out) {
        this.context = context.getApplicationContext();
        this.installs = installs;
        this.thread = thread;
        this.out = out;
        this.listener = state -> thread.post(() -> onState(state));
    }

    /** The id {@link Extensions} knows a community extension by; no native port's id has a colon. */
    static String portId(String id) {
        return "js:" + id;
    }

    void start(JsInstalls.Installed extension) {
        String id = extension.source.id;
        stop(id);
        sessions.put(id, new Session(extension));
        listen();
    }

    void stop(String id) {
        Session session = sessions.remove(id);
        if (session == null) return;
        session.stopped = true;
        show(() -> {
            if (session.sheet != null) session.sheet.dismiss();
        });
        installs.flush(session.extension);
        listen();
    }

    /** The worker is up: its settings first, then what's playing. */
    void ready(String id) {
        Session session = sessions.get(id);
        if (session == null) return;
        settingsChanged(id);
        Esperanto.PlayerState state = PlayerBridge.lastState();
        if (state != null && session.grant.permissions.contains(JsManifest.PLAYER_READ)) {
            out.event(id, "state", state(state));
        }
    }

    void settingsChanged(String id) {
        JsInstalls.Installed extension = installs.get(id);
        if (sessions.containsKey(id) && extension != null) out.event(id, "settings", installs.settings(extension));
    }

    /** The user tapped this extension's menu item, settings button or sheet row. */
    void tapped(String id) {
        Session session = sessions.get(id);
        if (session == null) return;
        session.tapUntil = SystemClock.elapsedRealtime() + TAP_MILLIS;
        session.uses.addAll(EnumSet.allOf(Use.class));
    }

    void menu(String id, String menuId, String uri) {
        String item = clean(uri);
        if (item == null || !sessions.containsKey(id)) return;
        tapped(id);
        try {
            out.event(id, "menu", new JSONObject().put("id", menuId).put("uri", item));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    void button(String id, String settingId) {
        if (!sessions.containsKey(id)) return;
        tapped(id);
        out.event(id, "button", settingId);
    }

    /** A {@code {call, method, args}} message from {@code id}'s worker. */
    void call(String id, JSONObject message) {
        Session session = sessions.get(id);
        Object number = message.opt("call");
        if (session == null || !(number instanceof Integer || number instanceof Long)) return;
        String method = message.optString("method");
        // Replies name it, so a long one can't make a big reply out of every call.
        if (method.length() > 40) method = method.substring(0, 40);
        Reply reply = new Reply(session, method, ((Number) number).longValue());
        // The prelude keeps to 8; past that, something else is posting.
        if (session.inFlight >= MAX_IN_FLIGHT) {
            session.inFlight++; // send() takes it back
            reply.error("Too many calls at once");
            return;
        }
        session.inFlight++;
        // A sheet waits for the user; anything else Spotify or the network never answers must not hold a slot.
        if (!"ui.sheet".equals(method)) thread.postDelayed(reply.timeout, TIMEOUT_MILLIS);
        JSONArray args = message.optJSONArray("args");
        try {
            dispatch(session, method, args == null ? new JSONArray() : args, reply);
        } catch (Refused | JsFetch.Refused e) {
            reply.error(e.getMessage());
        } catch (Throwable e) {
            Log.w("Spicetify", id + "'s " + method + " failed", e);
            reply.error("Failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    private void dispatch(Session session, String method, JSONArray args, Reply reply) throws Exception {
        switch (method) {
            case "player.next": next(session, args, reply); break;
            case "player.play": play(session, args, reply); break;
            case "player.playOrder": playOrder(session, args, reply); break;
            case "library.list": library(session, reply); break;
            case "library.tracks": tracks(session, args, reply); break;
            case "catalog.lookup": lookup(args, reply); break;
            case "storage.get":
                current(session);
                reply.ok(installs.stored(session.extension, key(args)));
                break;
            case "storage.set": store(session, args, reply); break;
            case "ui.toast": toast(session, args, reply); break;
            case "ui.status":
                Extensions.status(portId(session.id), JsManifest.oneLine(string(args.opt(0), 200, "the text")));
                reply.ok(null);
                break;
            case "ui.sheet": sheet(session, args, reply); break;
            case "ui.open": open(session, args, reply); break;
            case "ui.copy": copy(session, args, reply); break;
            case "fetch": fetch(session, args, reply); break;
            default: throw new Refused("There's no such call");
        }
    }

    // ---- The player ----

    /** What's playing, for a player call: none before a state arrives, and none while an ad plays. */
    private static Esperanto.PlayerState playable(Session session) throws Refused {
        need(session, JsManifest.PLAYER_CONTROL);
        Esperanto.PlayerState state = PlayerBridge.lastState();
        if (state == null) throw new Refused("Spotify hasn't said what's playing yet");
        if (state.advertisement || state.trackUri != null && state.trackUri.startsWith("spotify:ad:")) {
            throw new Refused("Not while an ad plays");
        }
        return state;
    }

    private static void guard(Session session) throws Refused {
        if (!session.guard.allow(SystemClock.elapsedRealtime())) {
            throw new Refused("5 player calls in 10 seconds is the most");
        }
    }

    private void next(Session session, JSONArray args, Reply reply) throws Refused {
        Esperanto.PlayerState state = playable(session);
        guard(session);
        String uid = args.isNull(0) ? null : string(args.opt(0), 200, "uid");
        if (uid != null && !uid.equals(state.trackUid) || state.trackUri == null || !Skips.claim(state, false)) {
            reply.ok(false);
            return;
        }
        Plays.skipNext(state, answer(reply, body -> {
            taken(body);
            reply.ok(true);
        }));
    }

    private void play(Session session, JSONArray args, Reply reply) throws Refused {
        playable(session);
        String uri = item(args.opt(0));
        String skipTo = args.isNull(1) ? null : item(args.opt(1));
        allowed(session, Use.PLAY);
        activity();
        guard(session);
        session.uses.remove(Use.PLAY);
        command(Esperanto.playContext(uri, skipTo), reply);
    }

    private void playOrder(Session session, JSONArray args, Reply reply) throws Refused {
        playable(session);
        String context = item(args.opt(0));
        JSONArray asked = args.optJSONArray(1);
        if (asked == null || asked.length() == 0 || asked.length() > MAX_ORDER) {
            throw new Refused("It takes 1 to 10,000 tracks");
        }
        List<String> uris = new ArrayList<>(asked.length());
        for (int i = 0; i < asked.length(); i++) {
            String uri = item(asked.opt(i));
            if (!PLAYABLE.matcher(uri).matches()) throw new Refused(uri + " can't be played in a list");
            uris.add(uri);
        }
        allowed(session, Use.PLAY);
        activity();
        guard(session);
        session.uses.remove(Use.PLAY);
        command(Esperanto.playOrder(context, uris), reply);
    }

    private void command(byte[] request, Reply reply) {
        PlayerBridge.call(Esperanto.CONTEXT_PLAYER, "Play", request, answer(reply, body -> {
            taken(body);
            reply.ok(null);
        }));
    }

    private static void taken(byte[] body) throws IOException, Refused {
        int error = Esperanto.parseResult(body);
        if (error == Esperanto.FORBIDDEN) throw new Refused("Spotify refused it");
        if (error != Esperanto.OK) throw new Refused("Spotify answered error " + error);
    }

    private void onState(Esperanto.PlayerState state) {
        JSONObject data = null;
        for (Session session : new ArrayList<>(sessions.values())) {
            if (!session.grant.permissions.contains(JsManifest.PLAYER_READ)) continue;
            if (data == null) data = state(state);
            out.event(session.id, "state", data);
        }
    }

    /** The stream stays open while anything with a player permission runs. */
    private void listen() {
        boolean wanted = false;
        for (Session session : sessions.values()) {
            wanted |= session.grant.permissions.contains(JsManifest.PLAYER_READ)
                    || session.grant.permissions.contains(JsManifest.PLAYER_CONTROL);
        }
        if (wanted == listening) return;
        listening = wanted;
        if (wanted) PlayerBridge.addStateListener(listener);
        else PlayerBridge.removeStateListener(listener);
    }

    static JSONObject state(Esperanto.PlayerState state) {
        try {
            JSONArray artists = new JSONArray();
            for (String artist : state.artistUris) {
                if (clean(artist) != null) artists.put(clean(artist));
            }
            return new JSONObject().put("trackUri", orNull(clean(state.trackUri))).put("uid", orNull(state.trackUid))
                    .put("contextUri", orNull(clean(state.contextUri))).put("albumUri", orNull(clean(state.albumUri)))
                    .put("artistUris", artists).put("title", orNull(state.title)).put("durationMs", state.duration)
                    .put("positionMs", state.positionAsOfTimestamp).put("positionAtMs", state.timestamp)
                    .put("speed", Double.isFinite(state.playbackSpeed) ? state.playbackSpeed : 0)
                    .put("paused", state.paused).put("isEpisode", state.episode).put("isAd", state.advertisement)
                    .put("explicit", state.explicit).put("liked", state.liked);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // ---- The library and the catalog ----

    private void library(Session session, Reply reply) throws Refused {
        need(session, JsManifest.LIBRARY_READ);
        Library.fetch(context, new Library.Callback() {
            @Override
            public void loaded(List<Library.Item> items) {
                thread.post(() -> {
                    try {
                        JSONArray list = new JSONArray();
                        for (Library.Item item : items) {
                            String uri = clean(item.uri);
                            if (uri == null) continue;
                            String type = Esperanto.LIKED_SONGS.equals(uri) ? "liked" : item.album ? "album" : "playlist";
                            list.put(new JSONObject().put("uri", uri).put("name", orNull(item.title)).put("type", type));
                        }
                        reply.ok(list);
                    } catch (JSONException e) {
                        reply.error(String.valueOf(e));
                    }
                });
            }

            @Override
            public void failed(String reason) {
                thread.post(() -> reply.error(known(reason)));
            }
        });
    }

    private void tracks(Session session, JSONArray args, Reply reply) throws Refused {
        need(session, JsManifest.LIBRARY_READ);
        String uri = item(args.opt(0));
        int offset = integer(args, 1, 0, 0, Integer.MAX_VALUE);
        int limit = integer(args, 2, 500, 1, MAX_ORDER);
        if (uri.startsWith("spotify:album:")) {
            PlayerBridge.call(Esperanto.METADATA, "GetEntity", Esperanto.getEntity(uri), answer(reply, body -> {
                List<String> all = Esperanto.parseAlbumTracks(body);
                int from = Math.min(offset, all.size());
                reply.ok(tracks(all.size(), all.subList(from, (int) Math.min((long) from + limit, all.size()))));
            }));
        } else if (uri.startsWith("spotify:playlist:")) {
            page(uri, offset, limit, 0, reply);
        } else {
            throw new Refused("Only a playlist, an album or Liked Songs has tracks");
        }
    }

    /** A page of a playlist or Liked Songs; a list the core is still loading is asked again, as Shuffle+ does. */
    private void page(String uri, int offset, int limit, int retries, Reply reply) {
        PlayerBridge.call(Esperanto.PLAYLIST, "Get", Esperanto.playlistGet(uri, offset, limit), answer(reply, body -> {
            Esperanto.PlaylistPage page = Esperanto.parsePlaylistGet(body);
            if (!page.loading) {
                reply.ok(tracks(page.length, page.uris));
            } else if (retries == RandomSong.LOADING_RETRIES) {
                throw new Refused("The playlist is still loading");
            } else {
                thread.postDelayed(() -> page(uri, offset, limit, retries + 1, reply), RandomSong.LOADING_RETRY_MILLIS);
            }
        }));
    }

    private static JSONObject tracks(int total, List<String> uris) throws JSONException {
        return new JSONObject().put("total", total).put("uris", clean(uris));
    }

    private void lookup(JSONArray args, Reply reply) throws Refused {
        JSONArray asked = args.optJSONArray(0);
        String limits = "It takes up to 100 tracks, up to 50 albums, or one artist";
        if (asked == null || asked.length() > 100) throw new Refused(limits);
        List<String> uris = new ArrayList<>();
        String kind = null;
        for (int i = 0; i < asked.length(); i++) {
            String uri = item(asked.opt(i));
            String type = uri.split(":")[1];
            // Spotify's catalog doesn't know local files.
            if ("local".equals(type)) type = "track";
            else uris.add(uri);
            if (kind != null && !kind.equals(type)) throw new Refused(limits);
            kind = type;
        }
        if (uris.isEmpty()) {
            reply.ok(new JSONArray());
            return;
        }
        if ("track".equals(kind)) {
            multiget(uris, reply, body -> {
                JSONArray found = new JSONArray();
                for (Catalog.Song song : Catalog.songs(body)) {
                    found.put(new JSONObject().put("uri", song.uri).put("name", song.name)
                            .put("artists", new JSONArray(song.artists)).put("artistUris", clean(song.artistUris))
                            .put("album", song.album).put("durationMs", song.millis).put("isrc", orNull(song.isrc)));
                }
                reply.ok(found);
            });
        } else if ("album".equals(kind) && asked.length() <= 50) {
            multiget(uris, reply, body -> {
                JSONArray found = new JSONArray();
                for (Catalog.Album album : Catalog.albums(body)) {
                    found.put(new JSONObject().put("uri", album.uri).put("name", album.name)
                            .put("releaseDate", orNull(date(album.date))).put("trackUris", clean(album.tracks)));
                }
                reply.ok(found);
            });
        } else if ("artist".equals(kind) && asked.length() == 1) {
            String uri = uris.get(0);
            PlayerBridge.call(Esperanto.METADATA, "GetEntity", Esperanto.getEntity(uri), answer(reply, body -> {
                JSONArray found = new JSONArray();
                try {
                    Catalog.Artist artist = Catalog.artist(body);
                    found.put(new JSONObject().put("uri", uri).put("name", artist.name)
                            .put("albumUris", clean(new ArrayList<>(artist.releases))));
                } catch (IOException unknown) {
                    Log.w("Spicetify", "No such artist", unknown);
                }
                reply.ok(found);
            }));
        } else {
            throw new Refused(limits);
        }
    }

    private void multiget(List<String> uris, Reply reply, RandomSong.Step then) {
        PlayerBridge.call(Esperanto.METADATA, "MultigetEntity", Catalog.multiget(uris), answer(reply, then));
    }

    /** yyyymmdd as far as it's known: "2019", "2019-05" or "2019-05-17"; null without a year. */
    static String date(int date) {
        int year = date / 10_000;
        int month = date / 100 % 100;
        int day = date % 100;
        if (year <= 0) return null;
        if (month <= 0) return String.valueOf(year);
        if (day <= 0) return String.format(Locale.ROOT, "%d-%02d", year, month);
        return String.format(Locale.ROOT, "%d-%02d-%02d", year, month, day);
    }

    // ---- Storage ----

    private static String key(JSONArray args) throws Refused {
        return string(args.opt(0), 100, "the key");
    }

    private void store(Session session, JSONArray args, Reply reply) throws Refused {
        current(session);
        try {
            installs.store(session.extension, key(args), args.opt(1));
        } catch (IOException full) {
            throw new Refused(full.getMessage());
        }
        if (!session.flushDue) {
            session.flushDue = true;
            thread.postDelayed(() -> {
                session.flushDue = false;
                installs.flush(session.extension);
            }, FLUSH_MILLIS);
        }
        reply.ok(null);
    }

    // ---- What the user sees ----

    private void toast(Session session, JSONArray args, Reply reply) throws Refused {
        String text = JsManifest.oneLine(string(args.opt(0), 200, "the text"));
        long now = SystemClock.elapsedRealtime();
        if (now < session.toastAfter) throw new Refused("One toast per 3 seconds");
        session.toastAfter = now + TOAST_MILLIS;
        show(() -> Toast.makeText(context, session.name + ": " + text, Toast.LENGTH_LONG).show());
        reply.ok(null);
    }

    private static final class Row {
        String id;
        String title;
        String description;
    }

    private void sheet(Session session, JSONArray args, Reply reply) throws Refused {
        allowed(session, Use.SHEET);
        JSONObject options = args.optJSONObject(0);
        if (options == null) throw new Refused("It takes {title, message, rows}");
        String title = JsManifest.oneLine(string(options.opt("title"), 60, "the title"));
        String message = options.isNull("message") ? null : string(options.opt("message"), 500, "the message");
        JSONArray asked = options.optJSONArray("rows");
        if (asked != null && asked.length() > 200) throw new Refused("A sheet holds 200 rows");
        List<Row> rows = new ArrayList<>();
        for (int i = 0; asked != null && i < asked.length(); i++) {
            JSONObject item = asked.optJSONObject(i);
            if (item == null) throw new Refused("A row is {id, title, description}");
            Row row = new Row();
            row.id = item.isNull("id") ? null : string(item.opt("id"), 100, "a row's id");
            row.title = JsManifest.oneLine(string(item.opt("title"), 100, "a row's title"));
            row.description = item.isNull("description") ? null : string(item.opt("description"), 200, "a row's description");
            rows.add(row);
        }
        if (session.sheetOpen) throw new Refused("A sheet is already open");
        Activity activity = activity();
        session.uses.remove(Use.SHEET);
        session.sheetOpen = true;
        main.post(() -> showSheet(session, activity, title, message, rows, reply));
    }

    private void showSheet(Session session, Activity activity, String title, String message, List<Row> rows, Reply reply) {
        try {
            if (session.stopped) return;
            // Its name and owner sit under its title, so it can't pass for Spotify.
            SpotifySheet sheet = new SpotifySheet(activity, title, session.name);
            LinearLayout list = SpotifyStyle.column(sheet.getContext());
            if (message != null) SpotifyStyle.infoRow(list, message, null);
            String[] chosen = {null};
            for (Row row : rows) {
                if (row.id == null) {
                    SpotifyStyle.infoRow(list, row.title, row.description);
                } else {
                    SpotifyStyle.actionRow(list, row.title, row.description, view -> {
                        chosen[0] = row.id;
                        sheet.dismiss();
                    });
                }
            }
            sheet.scrolling(list).secondary("Close");
            sheet.setOnDismissListener(closed -> {
                session.sheet = null;
                thread.post(() -> {
                    session.sheetOpen = false;
                    // The row tap allows what comes next, so it's granted before the reply goes.
                    if (chosen[0] != null && sessions.get(session.id) == session) tapped(session.id);
                    reply.ok(chosen[0]);
                });
            });
            session.sheet = sheet;
            sheet.show();
        } catch (Throwable e) {
            Log.w("Spicetify", "Couldn't show " + session.id + "'s sheet", e);
            thread.post(() -> {
                session.sheetOpen = false;
                reply.error("Couldn't show it");
            });
        }
    }

    private void open(Session session, JSONArray args, Reply reply) throws Refused, JsFetch.Refused {
        allowed(session, Use.OPEN);
        String url = string(args.opt(0), 2000, "the URL");
        String target;
        if (url.startsWith("spotify:")) {
            target = clean(url);
            if (target == null) throw new Refused("Only a Spotify item opens in Spotify");
        } else {
            URI uri = JsFetch.allowed(url, session.grant.hosts);
            String fragment = URI.create(url).getRawFragment(); // parsed by allowed() the same way
            target = uri + (fragment == null ? "" : "#" + fragment);
        }
        Activity activity = activity();
        session.uses.remove(Use.OPEN);
        show(() -> Links.open(activity, portId(session.id), target));
        reply.ok(null);
    }

    private void copy(Session session, JSONArray args, Reply reply) throws Refused {
        allowed(session, Use.COPY);
        String text = string(args.opt(0), 10_000, "the text");
        activity();
        session.uses.remove(Use.COPY);
        show(() -> {
            context.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(session.name, text));
            // From Android 13 the system shows what was copied.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(context, session.name + " copied text", Toast.LENGTH_SHORT).show();
            }
        });
        reply.ok(null);
    }

    private static Activity activity() throws Refused {
        Activity activity = ActivityTracker.resumed();
        if (activity == null) throw new Refused("Spotify isn't on screen");
        return activity;
    }

    private void show(Runnable work) {
        main.post(() -> {
            try {
                work.run();
            } catch (Throwable e) {
                Log.w("Spicetify", "A community extension's action failed", e);
            }
        });
    }

    // ---- The network ----

    private void fetch(Session session, JSONArray args, Reply reply) throws Refused, JsFetch.Refused {
        String url = string(args.opt(0), 8000, "the URL");
        String host = JsFetch.allowed(url, session.grant.hosts).getHost(); // a refusal doesn't count against the rate
        long now = SystemClock.elapsedRealtime();
        while (!session.fetches.isEmpty() && now - session.fetches.peekFirst() >= 60_000) session.fetches.pollFirst();
        if (session.fetches.size() >= FETCHES_A_MINUTE) throw new Refused("60 requests a minute is the most");
        session.fetches.addLast(now);
        session.requests.add(() -> {
            try {
                if (reply.done || session.stopped) return;
                JsFetch.Response response = JsFetch.get(url, session.grant.hosts);
                thread.post(() -> {
                    try {
                        reply.ok(new JSONObject().put("status", response.status).put("text", response.text));
                    } catch (JSONException e) {
                        reply.error(String.valueOf(e));
                    }
                });
            } catch (JsFetch.Refused e) {
                thread.post(() -> reply.error(e.getMessage()));
            } catch (Throwable e) {
                // Its words can name the phone's own address, so they stay here.
                Log.w("Spicetify", session.id + " couldn't fetch from " + host, e);
                thread.post(() -> reply.error("Couldn't reach " + host + " (" + e.getClass().getSimpleName() + ")"));
            } finally {
                thread.post(() -> {
                    session.fetching = false;
                    fetchNext(session);
                });
            }
        });
        fetchNext(session);
    }

    /** One request at a time for each extension, so none can take both of the fetch threads. */
    private static void fetchNext(Session session) {
        if (session.fetching || session.requests.isEmpty()) return;
        session.fetching = true;
        JsFetch.POOL.execute(session.requests.removeFirst());
    }

    // ---- Checking what's asked ----

    private static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    /** The storage is the installed extension's, not what an earlier one of the same id still runs. */
    private void current(Session session) throws Refused {
        if (installs.get(session.id) != session.extension) throw new Refused("It was replaced");
    }

    private static void need(Session session, String permission) throws Refused {
        if (!session.grant.permissions.contains(permission)) throw new Refused("It doesn't have " + permission);
    }

    private static void allowed(Session session, Use use) throws Refused {
        if (!session.uses.contains(use) || SystemClock.elapsedRealtime() > session.tapUntil) {
            throw new Refused("Only after a tap on its menu item, settings button or sheet row");
        }
    }

    private static String string(Object value, int max, String what) throws Refused {
        if (!(value instanceof String)) throw new Refused(what + " must be text");
        if (((String) value).length() > max) throw new Refused(what + " is over " + max + " characters");
        return (String) value;
    }

    private static int integer(JSONArray args, int index, int fallback, int min, int max) throws Refused {
        if (args.isNull(index)) return fallback;
        Object value = args.opt(index);
        if (!(value instanceof Integer) || (Integer) value < min || (Integer) value > max) {
            throw new Refused("A number must be from " + min + " to " + max);
        }
        return (Integer) value;
    }

    private static String item(Object value) throws Refused {
        String uri = value instanceof String ? clean((String) value) : null;
        if (uri == null) throw new Refused("That isn't a Spotify item URI");
        return uri;
    }

    /**
     * {@code uri} if it names an item: a track, album, artist, playlist, show, episode, chapter, clip or
     * local file. Liked Songs in any form is {@link Esperanto#LIKED_SONGS}, a playlist loses its owner's
     * name, and anything else is null, which keeps usernames and search terms from crossing.
     */
    static String clean(String uri) {
        if (uri == null || uri.length() > 2000) return null;
        if (Esperanto.isLikedSongs(uri)) return Esperanto.LIKED_SONGS;
        Matcher owned = USER_PLAYLIST.matcher(uri);
        if (owned.matches()) return "spotify:playlist:" + owned.group(1);
        return ITEM.matcher(uri).matches() ? uri : null;
    }

    private static JSONArray clean(List<String> uris) {
        JSONArray cleaned = new JSONArray();
        for (String uri : uris) {
            String item = clean(uri);
            if (item != null) cleaned.put(item);
        }
        return cleaned;
    }

    /** Spotify's words for a failure, only those that can't carry anything of the user's. */
    private static String known(String reason) {
        return reason != null && (reason.startsWith("status ") || PlayerBridge.NOT_CONNECTED.equals(reason))
                ? reason : "Spotify couldn't do that";
    }

    private static Object orNull(Object value) {
        return value == null ? JSONObject.NULL : value;
    }

    /** A bridge answer carried back to the JS thread; a failure, or anything {@code then} throws, rejects. */
    private PlayerBridge.Result answer(Reply reply, RandomSong.Step then) {
        return new PlayerBridge.Result() {
            @Override
            public void done(byte[] body) {
                thread.post(() -> {
                    try {
                        then.run(body);
                    } catch (Refused e) {
                        reply.error(e.getMessage());
                    } catch (Throwable e) {
                        Log.w("Spicetify", "A community extension's call failed", e);
                        reply.error("Spotify's answer couldn't be read");
                    }
                });
            }

            @Override
            public void failed(String reason) {
                thread.post(() -> reply.error(known(reason)));
            }
        };
    }
}
