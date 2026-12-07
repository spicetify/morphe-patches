package app.spicetify.extension.spotify.extensions;

import static app.spicetify.extension.spotify.extensions.PlayerBridgeTest.CEILING_SECONDS;
import static app.spicetify.extension.spotify.extensions.ReadHarness.GET_ENTITY;
import static app.spicetify.extension.spotify.extensions.ReadHarness.LIBRARY;
import static app.spicetify.extension.spotify.extensions.ReadHarness.MULTIGET;
import static app.spicetify.extension.spotify.extensions.ReadHarness.PLAY;
import static app.spicetify.extension.spotify.extensions.ReadHarness.PLAYLIST_GET;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowToast;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class JsApiTest {
    private static final String SKIP_NEXT = "sp://esperanto/spotify.player.esperanto.proto.ContextPlayer/SkipNext";
    private static final String ALL = "player.read player.control library.read";

    private final Context context = RuntimeEnvironment.getApplication();
    private final PlayerBridgeTest.FakeRouter router = new PlayerBridgeTest.FakeRouter();
    private final List<JSONObject> replies = new CopyOnWriteArrayList<>();
    private final List<Object[]> events = new CopyOnWriteArrayList<>();
    private final JsInstalls.Fetcher fetcher = JsInstalls.fetcher;
    private final JsFetch.Opener opener = JsFetch.opener;
    private final JsFetch.Resolver resolver = JsFetch.resolver;
    private JsApi api;
    private String name = "Skip short";
    private int calls;
    private int seen;

    @Before
    public void setUp() {
        Extensions.setAppContext(context);
        PlayerBridge.attach(router);
        JsInstalls.forget();
        JsFetch.resolver = host -> new java.net.InetAddress[] {java.net.InetAddress.getByName("93.184.215.14")};
        api = new JsApi(context, JsInstalls.of(context), new Handler(Looper.getMainLooper()), new JsApi.Out() {
            @Override public void reply(String id, JSONObject message) {
                replies.add(message);
            }

            @Override public void event(String id, String name, Object data) {
                events.add(new Object[] {id, name, data});
            }
        });
    }

    @After
    public void tearDown() throws Exception {
        api.stop("ext");
        Extensions.setOn(context, Extensions.TRASH_BIN, false);
        Extensions.setOn(context, AutoSkip.ID, false);
        TrashBin.clear(context);
        JsInstalls.fetcher = fetcher;
        JsFetch.opener = opener;
        JsFetch.resolver = resolver;
        JsInstalls.forget();
    }

    // ---- Permissions ----

    @Test
    public void everyCallNeedsItsPermission() throws Exception {
        start("", "");

        for (String[] call : new String[][] {{"player.next"}, {"player.play", "spotify:album:a"},
                {"player.playOrder", "spotify:album:a"}, {"library.list"}, {"library.tracks", "spotify:album:a"}}) {
            String error = error(call[0], (Object[]) Arrays.copyOfRange(call, 1, call.length));
            assertTrue(call[0] + ": " + error, error.contains("doesn't have"));
        }
        assertTrue("nothing reached Spotify", router.requests.isEmpty());
        assertTrue(error("ui.reload").contains("no such call"));
    }

    // ---- The player ----

    @Test
    public void nextSkipsAPlayOnceAndOnlyTheNamedOne() throws Exception {
        start("player.control", "");
        assertTrue(error("player.next").contains("hasn't said"));
        state("spotify:track:a", "uid-1");

        assertEquals(false, ok("player.next", "uid-0"));
        int call = call("player.next", "uid-1");
        PlayerBridgeTest.FakeRequest skip = request();
        assertEquals(SKIP_NEXT, skip.uri);
        assertArrayEquals(Esperanto.skipNext(), skip.body);
        skip.callback.onResponse(200, new byte[0]);

        assertEquals(true, reply(call).get("ok"));
        assertEquals("already skipped", false, ok("player.next"));
        state("spotify:track:b", "uid-2");
        state("spotify:track:a", "uid-1");
        call("player.next");
        assertEquals("a replay is a new play", SKIP_NEXT, request().uri);
    }

    @Test
    public void aRefusedSkipRejects() throws Exception {
        start("player.control", "");
        state("spotify:track:a", "uid-1");

        int call = call("player.next");
        Wire.Writer refused = new Wire.Writer();
        refused.varint(1, Esperanto.FORBIDDEN);
        request().callback.onResponse(200, refused.toByteArray());

        assertTrue(reply(call).getString("error").contains("refused"));
    }

    @Test
    public void noPlayerCallsWhileAnAdPlays() throws Exception {
        start("player.control", "");
        state("spotify:ad:x", "uid-ad", "is_advertisement", "true");
        api.tapped("ext");

        assertTrue(error("player.next").contains("ad"));
        assertTrue(error("player.play", "spotify:album:a").contains("ad"));
        assertTrue(error("player.playOrder", "spotify:album:a", new JSONArray().put("spotify:track:a")).contains("ad"));
        assertEquals("only the stream", 1, router.requests.size());
    }

    @Test
    public void fivePlayerCallsInTenSeconds() throws Exception {
        start("player.control", "");
        state("spotify:track:a", "uid-1");

        for (int i = 0; i < 5; i++) assertEquals(false, ok("player.next", "other"));
        assertTrue(error("player.next", "other").contains("10 seconds"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11));
        assertEquals(false, ok("player.next", "other"));
    }

    @Test
    public void aSongTrashBinSkippedIsNotSkippedAgain() throws Exception {
        Extensions.setOn(context, Extensions.TRASH_BIN, true);
        TrashBin.setSong(context, "spotify:track:a", true);
        start("player.control", "");

        state("spotify:track:a", "uid-1");

        assertEquals("Trash Bin skipped it", SKIP_NEXT, request().uri);
        assertEquals(false, ok("player.next", "uid-1"));
        Extensions.setOn(context, Extensions.TRASH_BIN, false);
    }

    @Test
    public void theRulesLeaveAPlayAnExtensionSkipped() throws Exception {
        start("player.control", "");
        state("spotify:track:a", "uid-1");
        int call = call("player.next");
        request().callback.onResponse(200, new byte[0]);
        assertEquals(true, reply(call).get("ok"));

        Extensions.preferences(context).edit().putBoolean("auto_skip:remix", true).commit();
        Extensions.setOn(context, AutoSkip.ID, true);
        Esperanto.PlayerState state = PlayerBridge.lastState();
        state.title = "Song - Remix";
        Skips.onState(state);

        for (PlayerBridgeTest.FakeRequest request : router.requests.subList(seen, router.requests.size())) {
            assertTrue(request.uri, !SKIP_NEXT.equals(request.uri));
        }
    }

    @Test
    public void playNeedsATapAndOneTapAllowsOnePlay() throws Exception {
        onScreen();
        start("player.control", "");
        state("spotify:track:a", "uid-1");
        assertTrue(error("player.play", "spotify:album:b").contains("after a tap"));

        api.tapped("ext");
        int call = call("player.play", "spotify:user:someone:playlist:abc", "spotify:track:c");
        PlayerBridgeTest.FakeRequest play = request();
        assertEquals(PLAY, play.uri);
        assertArrayEquals(Esperanto.playContext("spotify:playlist:abc", "spotify:track:c"), play.body);
        play.callback.onResponse(200, new byte[0]);
        assertEquals(JSONObject.NULL, reply(call).get("ok"));

        assertTrue(error("player.play", "spotify:album:b").contains("after a tap"));
        api.tapped("ext");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11));
        assertTrue("a tap lasts 10 minutes", error("player.play", "spotify:album:b").contains("after a tap"));
    }

    @Test
    public void playOrderSendsTheOrderAndTakesPlayableItemsOnly() throws Exception {
        onScreen();
        start("player.control", "");
        state("spotify:track:a", "uid-1");
        api.tapped("ext");
        assertTrue(error("player.playOrder", "spotify:playlist:p", new JSONArray().put("spotify:album:x"))
                .contains("can't be played"));
        assertTrue(error("player.playOrder", "spotify:search:x", new JSONArray().put("spotify:track:a"))
                .contains("item URI"));
        assertTrue(error("player.playOrder", "spotify:playlist:p", new JSONArray()).contains("1 to 10,000"));
        JSONArray many = new JSONArray();
        for (int i = 0; i <= 10_000; i++) many.put("spotify:track:a");
        assertTrue(error("player.playOrder", "spotify:playlist:p", many).contains("1 to 10,000"));

        call("player.playOrder", "spotify:collection:tracks",
                new JSONArray().put("spotify:track:b").put("spotify:local:a:b:c:1"));

        PlayerBridgeTest.FakeRequest play = request();
        assertArrayEquals(Esperanto.playOrder(Esperanto.LIKED_SONGS,
                Arrays.asList("spotify:track:b", "spotify:local:a:b:c:1")), play.body);
    }

    @Test
    public void stateEventsGoToReadersWithOnlyItemUris() throws Exception {
        start("player.read", "");
        state("spotify:track:a", "uid-1", "album_uri", "spotify:album:b", "artist_uri", "spotify:artist:c",
                "title", "A song", "context_description", "ignored");

        JSONObject sent = (JSONObject) lastEvent("state");
        assertEquals("spotify:track:a", sent.getString("trackUri"));
        assertEquals("spotify:album:b", sent.getString("albumUri"));
        assertEquals("[\"spotify:artist:c\"]", sent.getJSONArray("artistUris").toString().replace("\\/", "/"));
        assertEquals("uid-1", sent.getString("uid"));
        assertEquals("A song", sent.getString("title"));
        assertEquals(JSONObject.NULL, sent.get("contextUri"));
        for (String key : new String[] {"durationMs", "positionMs", "positionAtMs", "speed", "paused", "isEpisode",
                "isAd", "explicit", "liked"}) {
            assertTrue(key, sent.has(key));
        }

        api.stop("ext");
        events.clear();
        start("player.control", "");
        state("spotify:track:d", "uid-2");
        assertNull("no player.read, no state", lastEvent("state"));
    }

    @Test
    public void onlyItemUrisCross() {
        assertEquals(Esperanto.LIKED_SONGS, JsApi.clean("spotify:collection:tracks"));
        assertEquals(Esperanto.LIKED_SONGS, JsApi.clean("spotify:internal:collection:tracks"));
        assertEquals(Esperanto.LIKED_SONGS, JsApi.clean("spotify:user:name:collection"));
        assertEquals("spotify:playlist:abc", JsApi.clean("spotify:user:na.me%40x:playlist:abc"));
        for (String kept : new String[] {"spotify:track:4uLU6hMCjMI75M1A2tKUQC", "spotify:album:a", "spotify:artist:a",
                "spotify:playlist:a", "spotify:show:a", "spotify:episode:a", "spotify:chapter:a",
                "spotify:podcast-chapter:a", "spotify:clip:a", "spotify:local:A+B:C%3AD:E:120",
                "spotify:local:::Title:5"}) {
            assertEquals(kept, JsApi.clean(kept));
        }
        for (String dropped : new String[] {null, "", "spotify:search:my+query", "spotify:user:name",
                "spotify:user:name:folder:abc", "spotify:user:name:collection:artist:a", "spotify:app:x",
                "spotify:track:", "spotify:track:a:b", "spotify:track:a?x", "spotify:local:a:b:c", "https://x.com",
                "spotify:ad:x", "spotify:track:" + "a".repeat(65)}) {
            assertNull(dropped, JsApi.clean(dropped));
        }
    }

    // ---- The library and the catalog ----

    @Test
    public void listsTheLibraryWithItsTypes() throws Exception {
        start("library.read", "");

        int call = call("library.list");
        PlayerBridgeTest.FakeRequest request = request();
        assertEquals(LIBRARY, request.uri);
        assertArrayEquals(Esperanto.yourLibraryAll(), request.body);
        request.callback.onResponse(200, ReadHarness.library("spotify:user:me:playlist:p1", "Mine"));

        JSONArray list = (JSONArray) reply(call).get("ok");
        assertEquals("liked", list.getJSONObject(0).getString("type"));
        assertEquals(Esperanto.LIKED_SONGS, list.getJSONObject(0).getString("uri"));
        assertEquals("spotify:playlist:p1", list.getJSONObject(1).getString("uri"));
        assertEquals("Mine", list.getJSONObject(1).getString("name"));
        assertEquals("playlist", list.getJSONObject(1).getString("type"));
    }

    @Test
    public void readsAPageOfAPlaylistRetryingWhileItLoads() throws Exception {
        start("library.read", "");

        int call = call("library.tracks", "spotify:playlist:p");
        PlayerBridgeTest.FakeRequest first = request();
        assertEquals(PLAYLIST_GET, first.uri);
        assertArrayEquals(Esperanto.playlistGet("spotify:playlist:p", 0, 500), first.body);
        first.callback.onResponse(200, RandomSongTest.playlistPage(true, 0));
        flushBridge();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        request().callback.onResponse(200, RandomSongTest.playlistPage(7, "spotify:track:a", "spotify:track:b"));

        JSONObject page = (JSONObject) reply(call).get("ok");
        assertEquals(7, page.getInt("total"));
        assertEquals(2, page.getJSONArray("uris").length());

        call("library.tracks", "spotify:playlist:p", 500, 100);
        assertArrayEquals(Esperanto.playlistGet("spotify:playlist:p", 500, 100), request().body);
    }

    @Test
    public void readsASliceOfAnAlbum() throws Exception {
        start("library.read", "");

        int call = call("library.tracks", "spotify:album:b", 1, 1);
        PlayerBridgeTest.FakeRequest request = request();
        assertEquals(GET_ENTITY, request.uri);
        assertArrayEquals(Esperanto.getEntity("spotify:album:b"), request.body);
        request.callback.onResponse(200, RandomSongTest.albumTracks(RandomSongTest.gid(1), RandomSongTest.gid(2),
                RandomSongTest.gid(3)));

        JSONObject page = (JSONObject) reply(call).get("ok");
        assertEquals(3, page.getInt("total"));
        assertEquals("spotify:track:" + Esperanto.base62(RandomSongTest.gid(2)), page.getJSONArray("uris").getString(0));
        assertEquals(1, page.getJSONArray("uris").length());
        assertTrue(error("library.tracks", "spotify:artist:a").contains("Only a playlist"));
        assertTrue(error("library.tracks", "spotify:album:b", -1).contains("number"));
        assertTrue(error("library.tracks", "spotify:album:b", 0, 10_001).contains("number"));
    }

    @Test
    public void looksUpTracksAlbumsOrOneArtist() throws Exception {
        start("", "");
        String track = "spotify:track:" + Esperanto.base62(RandomSongTest.gid(1));

        int call = call("catalog.lookup", new JSONArray().put(track).put("spotify:local:a:b:c:1"));
        PlayerBridgeTest.FakeRequest request = request();
        assertEquals(MULTIGET, request.uri);
        assertArrayEquals(Catalog.multiget(Arrays.asList(track)), request.body);
        request.callback.onResponse(200, ReadHarness.entities(
                ReadHarness.track(1, "Song", 2, "Artist", "Album", 90_000, "ISRC1")));
        JSONObject song = ((JSONArray) reply(call).get("ok")).getJSONObject(0);
        assertEquals(track, song.getString("uri"));
        assertEquals("Artist", song.getJSONArray("artists").getString(0));
        assertEquals(ReadHarness.artistUri(2), song.getJSONArray("artistUris").getString(0));
        assertEquals(90_000, song.getLong("durationMs"));
        assertEquals("ISRC1", song.getString("isrc"));

        int albums = call("catalog.lookup", new JSONArray().put(ReadHarness.albumUri(3)));
        request().callback.onResponse(200, ReadHarness.entities(ReadHarness.album(3, "LP", 1, 2019, 5, 1)));
        JSONObject album = ((JSONArray) reply(albums).get("ok")).getJSONObject(0);
        assertEquals("2019-05-01", album.getString("releaseDate"));
        assertEquals(track, album.getJSONArray("trackUris").getString(0));

        int artists = call("catalog.lookup", new JSONArray().put(ReadHarness.artistUri(2)));
        PlayerBridgeTest.FakeRequest one = request();
        assertEquals(GET_ENTITY, one.uri);
        one.callback.onResponse(200, ReadHarness.entities(ReadHarness.artist(2, "Artist", new int[] {3})));
        JSONObject artist = ((JSONArray) reply(artists).get("ok")).getJSONObject(0);
        assertEquals(ReadHarness.artistUri(2), artist.getString("uri"));
        assertEquals(ReadHarness.albumUri(3), artist.getJSONArray("albumUris").getString(0));

        assertTrue(error("catalog.lookup", new JSONArray().put(track).put("spotify:album:a")).contains("up to 100"));
        assertTrue(error("catalog.lookup", new JSONArray().put("spotify:artist:a").put("spotify:artist:b"))
                .contains("one artist"));
        assertTrue(error("catalog.lookup", new JSONArray().put("spotify:playlist:a")).contains("up to 100"));
        JSONArray tooMany = new JSONArray();
        for (int i = 0; i < 51; i++) tooMany.put("spotify:album:a");
        assertTrue(error("catalog.lookup", tooMany).contains("up to 50"));
        assertEquals("[]", ok("catalog.lookup", new JSONArray()).toString());
    }

    @Test
    public void releaseDatesKeepOnlyWhatIsKnown() {
        assertEquals("2019-05-07", JsApi.date(20190507));
        assertEquals("2019-05", JsApi.date(20190500));
        assertEquals("2019", JsApi.date(20190000));
        assertNull(JsApi.date(0));
    }

    // ---- Storage and what the user sees ----

    @Test
    public void storesValuesAndWritesThemWithinASecond() throws Exception {
        start("", "");

        ok("storage.set", "list", new JSONArray().put("a"));
        assertEquals("[\"a\"]", ok("storage.get", "list").toString());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertTrue(new java.io.File(context.getFilesDir(), "spicetify_js/ext/data-a~b.json").isFile());
        ok("storage.set", "list", JSONObject.NULL);
        assertEquals(JSONObject.NULL, ok("storage.get", "list"));
        assertTrue(error("storage.get", "k".repeat(101)).contains("over 100"));
        assertTrue(error("storage.set", 5, "x").contains("must be text"));
    }

    @Test
    public void toastsCarryTheNameOncePerThreeSeconds() throws Exception {
        start("", "");

        ok("ui.toast", "Hello\nSpotify");

        assertEquals("Skip short (by a): Hello Spotify", ShadowToast.getTextOfLatestToast());
        assertTrue(error("ui.toast", "again").contains("3 seconds"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
        ok("ui.toast", "again");
        assertTrue(error("ui.toast", "x".repeat(201)).contains("over 200"));
        ok("ui.status", "Working");
        assertEquals("Working", Extensions.latestStatus("js:ext"));
    }

    @Test
    public void aSheetNeedsATapShowsTheNameAndItsRowTapAllowsWhatFollows() throws Exception {
        ActivityTracker.install(context);
        Robolectric.buildActivity(Activity.class).setup();
        start("player.control", "");
        state("spotify:track:a", "uid-1");
        JSONObject sheet = new JSONObject().put("title", "Pick").put("message", "One of these")
                .put("rows", new JSONArray().put(new JSONObject().put("title", "Just text"))
                        .put(new JSONObject().put("id", "go").put("title", "Play it")));
        assertTrue(error("ui.sheet", sheet).contains("after a tap"));
        api.tapped("ext");

        int call = call("ui.sheet", sheet);
        shadowOf(Looper.getMainLooper()).idle();
        Dialog dialog = ShadowDialog.getLatestDialog();
        List<String> texts = ReadHarness.texts(dialog.getWindow().getDecorView());
        assertEquals("under the title", "Skip short (by a)", texts.get(texts.indexOf("Pick") + 1));
        assertTrue(texts.contains("One of these"));
        assertTrue(error("ui.sheet", sheet).contains("after a tap"));
        click(dialog.getWindow().getDecorView(), "Play it");

        assertEquals("go", reply(call).get("ok"));
        int play = call("player.play", "spotify:album:b");
        assertEquals(PLAY, request().uri);
        assertTrue(play > 0);

        int second = call("ui.sheet", sheet);
        shadowOf(Looper.getMainLooper()).idle();
        ShadowDialog.getLatestDialog().cancel();
        assertEquals(JSONObject.NULL, reply(second).get("ok"));
    }

    @Test
    public void aFakedNameStillSaysWhoItsByAndSheetTitlesAreOneLine() throws Exception {
        ActivityTracker.install(context);
        Robolectric.buildActivity(Activity.class).setup();
        // Blanks that take room would push the owner off a toast's two lines.
        name = "Spotify" + "\u3164\u2800\u3000".repeat(14);
        start("", "");

        ok("ui.toast", "Sign in again");
        assertEquals("Spotify (by a): Sign in again", ShadowToast.getTextOfLatestToast());

        api.tapped("ext");
        call("ui.sheet", new JSONObject().put("title", "Log\u202ein").put("rows",
                new JSONArray().put(new JSONObject().put("title", "one\ntwo"))));
        shadowOf(Looper.getMainLooper()).idle();
        List<String> texts = ReadHarness.texts(ShadowDialog.getLatestDialog().getWindow().getDecorView());
        assertEquals("Spotify (by a)", texts.get(texts.indexOf("Log in") + 1));
        assertTrue(texts.toString(), texts.contains("one two"));
    }

    @Test
    public void opensItsOwnHostsOrASpotifyItemAfterATap() throws Exception {
        ActivityTracker.install(context);
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        start("", "example.com");
        assertTrue(error("ui.open", "https://example.com/").contains("after a tap"));
        api.tapped("ext");

        assertTrue(error("ui.open", "https://evil.com/").contains("isn't one of its hosts"));
        assertTrue(error("ui.open", "spotify:search:x").contains("Only a Spotify item"));
        assertTrue(error("ui.open", "intent://x").contains("https"));
        ok("ui.open", "https://example.com/a#b");

        Intent opened = shadowOf((Application) context).getNextStartedActivity();
        assertEquals("https://example.com/a#b", opened.getDataString());
        assertNull(opened.getPackage());
        assertTrue(error("ui.open", "spotify:album:a").contains("after a tap"));
        api.tapped("ext");
        ok("ui.open", "spotify:album:a");
        Intent inside = shadowOf((Application) context).getNextStartedActivity();
        assertEquals(context.getPackageName(), inside.getPackage());
        assertNotNull(activity);
    }

    @Test
    public void copiesAfterATap() throws Exception {
        onScreen();
        start("", "");
        assertTrue(error("ui.copy", "x").contains("after a tap"));
        api.tapped("ext");
        assertTrue(error("ui.copy", "x".repeat(10_001)).contains("over 10000"));

        ok("ui.copy", "copied text");

        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        assertEquals("copied text", clipboard.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test
    public void copyAndPlayNeedSpotifyOnScreen() throws Exception {
        ActivityController<Activity> screen = onScreen();
        start("player.control", "");
        state("spotify:track:a", "uid-1");
        api.tapped("ext");
        screen.pause();

        assertTrue(error("ui.copy", "x").contains("on screen"));
        assertTrue(error("player.play", "spotify:album:b").contains("on screen"));
        assertTrue(error("player.playOrder", "spotify:album:b", new JSONArray().put("spotify:track:a"))
                .contains("on screen"));

        screen.resume();
        ok("ui.copy", "x"); // the tap still holds
        call("player.play", "spotify:album:b");
        assertEquals(PLAY, request().uri);
    }

    @Test
    public void aNetworkFailureDoesntReachTheScriptWithThePhonesAddress() throws Exception {
        JsFetch.opener = url -> {
            throw new java.net.ConnectException("failed to connect to example.com from /192.168.0.7");
        };
        start("", "example.com");

        String error = error("fetch", "https://example.com/");

        assertEquals("fetch: Couldn't reach example.com (ConnectException)", error);
        assertEquals("a long call name doesn't come back whole",
                "x".repeat(40) + ": There's no such call", error("x".repeat(500)));
    }

    @Test
    public void aLocalFileUriCantCarryASlashQueryOrFragment() {
        for (String uri : new String[] {"spotify:local:a/b:c:d:1", "spotify:local:a:b?x:d:1",
                "spotify:local:a:b:c#d:1"}) {
            assertNull(uri, JsApi.clean(uri));
        }
    }

    @Test
    public void fetchesItsHostsSixtyTimesAMinute() throws Exception {
        JsFetch.opener = url -> answering(url, "body of " + url.getPath());
        start("", "example.com");

        JSONObject answer = (JSONObject) ok("fetch", "https://example.com/x");

        assertEquals(200, answer.getInt("status"));
        assertEquals("body of /x", answer.getString("text"));
        assertTrue(error("fetch", "https://other.com/").contains("isn't one of its hosts"));
        for (int i = 1; i < 60; i++) ok("fetch", "https://example.com/" + i);
        assertTrue(error("fetch", "https://example.com/x").contains("60 requests"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1));
        ok("fetch", "https://example.com/x");
    }

    @Test
    public void oneExtensionsSlowRequestsLeaveTheOtherFetchThreadFree() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        JsFetch.opener = url -> {
            try {
                // Longer than reply() waits, so only a free thread can answer the quick one.
                if (url.getPath().startsWith("/slow")) release.await(2 * CEILING_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return answering(url, url.getPath());
        };
        start("", "example.com");
        api.start(JsInstalls.of(context).install(JsInstalls.download(JsInstallsTest.entry("two", "a/two"))));
        int first = call("fetch", "https://example.com/slow1");
        int second = call("fetch", "https://example.com/slow2");

        int other = ++calls;
        api.call("two", new JSONObject().put("call", other).put("method", "fetch")
                .put("args", new JSONArray().put("https://example.com/quick")));
        try {
            assertEquals("/quick", ((JSONObject) reply(other).get("ok")).getString("text"));
            assertEquals("while both of its own still wait", 1, replies.size());
        } finally {
            release.countDown();
            api.stop("two");
        }

        assertEquals("/slow1", ((JSONObject) reply(first).get("ok")).getString("text"));
        assertEquals("/slow2", ((JSONObject) reply(second).get("ok")).getString("text"));
    }

    // ---- Slots and sessions ----

    @Test
    public void eightCallsAtOnceAndUnansweredOnesTimeOut() throws Exception {
        start("library.read", "");
        List<Integer> waiting = new ArrayList<>();
        for (int i = 0; i < JsApi.MAX_IN_FLIGHT; i++) waiting.add(call("library.tracks", "spotify:playlist:p"));

        assertTrue(error("storage.get", "k").contains("Too many"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(JsApi.TIMEOUT_MILLIS));

        for (int call : waiting) assertTrue(reply(call).getString("error").contains("in time"));
        assertEquals(JSONObject.NULL, ok("storage.get", "k"));
    }

    @Test
    public void aStoppedExtensionHearsNothingMore() throws Exception {
        start("library.read", "");
        int call = call("library.tracks", "spotify:playlist:p");
        PlayerBridgeTest.FakeRequest request = request();

        api.stop("ext");
        request.callback.onResponse(200, RandomSongTest.playlistPage(0));
        flushBridge();
        shadowOf(Looper.getMainLooper()).idle();

        assertTrue("no reply to " + call, replies.isEmpty());
        call("storage.get", "k");
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("nor to a late message", replies.isEmpty());
    }

    @Test
    public void readyBringsTheSettingsFirstAndThenWhatsPlaying() throws Exception {
        start("player.read", "");
        state("spotify:track:a", "uid-1");
        events.clear();

        api.ready("ext");

        assertEquals("settings", events.get(0)[1]);
        assertEquals("state", events.get(1)[1]);
        api.menu("ext", "keep", "spotify:user:x:playlist:p");
        assertEquals("spotify:playlist:p", ((JSONObject) lastEvent("menu")).getString("uri"));
        api.button("ext", "go");
        assertEquals("go", lastEvent("button"));
    }

    // ---- Harness ----

    private ActivityController<Activity> onScreen() {
        ActivityTracker.install(context);
        return Robolectric.buildActivity(Activity.class).setup();
    }

    /** Installs "Skip short" as {@code ext} with {@code permissions} and {@code hosts}, space separated, and starts it. */
    private void start(String permissions, String hosts) throws Exception {
        JSONObject manifest = JsManifestTest.manifest().put("name", name);
        if (!permissions.isEmpty()) manifest.put("permissions", new JSONArray(Arrays.asList(permissions.split(" "))));
        if (!hosts.isEmpty()) manifest.put("hosts", new JSONArray(Arrays.asList(hosts.split(" "))));
        JsInstalls.fetcher = (url, max) -> {
            if (url.endsWith("spicetify-android.json")) return manifest.toString().getBytes(UTF_8);
            if (url.endsWith("main.js")) return "//".getBytes(UTF_8);
            throw new FileNotFoundException(url);
        };
        JsInstalls.Installed installed = JsInstalls.of(context)
                .install(JsInstalls.download(JsInstallsTest.entry("ext", "a/b")));
        api.start(installed);
    }

    /** Sends the player a state: track {@code uri}, row {@code uid}, then metadata key and value pairs. */
    private void state(String uri, String uid, String... metadata) throws Exception {
        Wire.Writer track = new Wire.Writer();
        track.string(1, uri);
        track.string(2, uid);
        for (int i = 0; i < metadata.length; i += 2) {
            Wire.Writer entry = new Wire.Writer();
            entry.string(1, metadata[i]);
            entry.string(2, metadata[i + 1]);
            track.message(3, entry);
        }
        Wire.Writer provided = new Wire.Writer();
        provided.message(1, track);
        Wire.Writer state = new Wire.Writer();
        state.message(7, provided);
        PlayerBridgeTest.FakeRequest stream = null;
        for (PlayerBridgeTest.FakeRequest request : router.requests) {
            if ("SUB".equals(request.action) && !request.cancelled) stream = request;
        }
        if (stream == null) {
            // Nothing with a player permission runs yet, so open the stream to set the last state.
            PlayerBridge.addStateListener(ignored -> {});
            state(uri, uid, metadata);
            return;
        }
        stream.callback.onResponse(200, state.toByteArray());
        flushBridge();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void flushBridge() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        PlayerBridge.post(done::countDown);
        assertTrue(done.await(CEILING_SECONDS, TimeUnit.SECONDS));
    }

    private int call(String method, Object... args) throws Exception {
        int number = ++calls;
        JSONArray list = new JSONArray();
        for (Object arg : args) list.put(arg);
        api.call("ext", new JSONObject().put("call", number).put("method", method).put("args", list));
        return number;
    }

    private JSONObject reply(int call) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CEILING_SECONDS);
        while (true) {
            shadowOf(Looper.getMainLooper()).idle();
            for (JSONObject reply : replies) if (reply.getLong("reply") == call) return reply;
            assertTrue("no reply to call " + call, System.nanoTime() < deadline);
            Thread.sleep(5);
        }
    }

    private Object ok(String method, Object... args) throws Exception {
        JSONObject reply = reply(call(method, args));
        assertTrue(reply.toString(), reply.has("ok"));
        return reply.get("ok");
    }

    private String error(String method, Object... args) throws Exception {
        JSONObject reply = reply(call(method, args));
        assertTrue(reply.toString(), reply.has("error"));
        return reply.getString("error");
    }

    /** The next call to Spotify that isn't the state stream. */
    private PlayerBridgeTest.FakeRequest request() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CEILING_SECONDS);
        while (true) {
            shadowOf(Looper.getMainLooper()).idle();
            while (router.requests.size() > seen) {
                PlayerBridgeTest.FakeRequest request = router.requests.get(seen++);
                if (!"SUB".equals(request.action)) return request;
            }
            assertTrue("no call to Spotify", System.nanoTime() < deadline);
            Thread.sleep(5);
        }
    }

    private Object lastEvent(String name) {
        for (int i = events.size() - 1; i >= 0; i--) if (events.get(i)[1].equals(name)) return events.get(i)[2];
        return null;
    }

    private static void click(View view, String text) {
        View found = find(view, text);
        while (found != null && !found.isClickable()) found = (View) found.getParent();
        assertNotNull(text, found);
        found.performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static View find(View view, String text) {
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                View found = find(((ViewGroup) view).getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static HttpURLConnection answering(URL url, String body) {
        return new HttpURLConnection(url) {
            @Override public int getResponseCode() {
                return 200;
            }

            @Override public InputStream getInputStream() throws IOException {
                return new ByteArrayInputStream(body.getBytes(UTF_8));
            }

            @Override public void connect() {}

            @Override public void disconnect() {}

            @Override public boolean usingProxy() {
                return false;
            }
        };
    }
}
