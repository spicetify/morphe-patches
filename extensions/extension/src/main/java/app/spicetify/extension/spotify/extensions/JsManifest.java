package app.spicetify.extension.spotify.extensions;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * A community extension's {@code spicetify-android.json}, the registry that lists it and what a grant
 * covers. The rules match {@code scripts/check-registry.py} and {@code docs/extensions.md}, lengths
 * counted as {@link String#length()} does. Everything read here is an outside author's.
 */
public final class JsManifest {
    public static final String PLAYER_READ = "player.read";
    public static final String PLAYER_CONTROL = "player.control";
    public static final String LIBRARY_READ = "library.read";
    private static final List<String> PERMISSIONS = Arrays.asList(PLAYER_READ, PLAYER_CONTROL, LIBRARY_READ);
    /** The id of the one unlisted extension an author tries; no registry entry may take it. */
    public static final String TEST = "test";

    static final int MAX_MANIFEST_BYTES = 16 * 1024;
    static final int MAX_SCRIPT_BYTES = 512 * 1024;
    static final int MAX_REGISTRY_BYTES = 256 * 1024;
    private static final int MAX_ENTRIES = 500;

    /** Local names, then Spotify's own domains and the links its app opens. Each also covers its subdomains. */
    private static final List<String> BANNED_HOSTS = Arrays.asList("localhost", "local", "internal", "lan",
            "home.arpa", "spotify.com", "spotify.net", "spoti.fi", "spotify.link", "spotify.app.link",
            "spotify-alternate.app.link", "spotify.test-app.link", "spotify-alternate.test-app.link", "scdn.co",
            "spotifycdn.com");
    /** Two labels or more; the last starts with a letter, as every TLD does and no form of IP address does. */
    private static final Pattern NAME = Pattern.compile(
            "([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9._/-]+");
    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+");
    private static final Pattern ENTRY_ID = Pattern.compile("[a-z0-9-]{3,40}");
    private static final Pattern ITEM_ID = Pattern.compile("[a-z0-9_]{1,32}");
    /** Control characters and the ones that reorder text, which could dress a name up as something else. */
    private static final Pattern UNSEEN = Pattern.compile(
            "[\\p{Cc}\\u061c\\u200e\\u200f\\u2028\\u2029\\u202a-\\u202e\\u2066-\\u2069]");
    /** Spaces and blank letters that take room, which could push what follows a name off a toast. */
    private static final Pattern PADDING = Pattern.compile("[\\p{Zs}\\u115f\\u1160\\u2800\\u3164\\uffa0]+");

    public final String name;
    public final String description;
    public final String version;
    /** The script's path under the manifest's folder. */
    final String script;
    public final Set<String> permissions;
    public final List<String> hosts;
    final List<Menu> menus;
    final List<Setting> settings;

    private JsManifest(String name, String description, String version, String script, Set<String> permissions,
            List<String> hosts, List<Menu> menus, List<Setting> settings) {
        this.name = name;
        this.description = description;
        this.version = version;
        this.script = script;
        this.permissions = Collections.unmodifiableSet(permissions);
        this.hosts = Collections.unmodifiableList(hosts);
        this.menus = Collections.unmodifiableList(menus);
        this.settings = Collections.unmodifiableList(settings);
    }

    public boolean hasMenus() {
        return !menus.isEmpty();
    }

    /** One item the extension adds to song, artist or playlist menus. */
    static final class Menu {
        final String id;
        final Set<String> on;
        final String title;

        Menu(String id, Set<String> on, String title) {
            this.id = id;
            this.on = on;
            this.title = title;
        }
    }

    /** One row in the extension's settings sheet. */
    static final class Setting {
        final String id;
        /** toggle, text or button. */
        final String type;
        final String title;
        /** Null without one. */
        final String description;
        /** A Boolean for a toggle, a String for text, null for a button. */
        final Object fallback;

        Setting(String id, String type, String title, String description, Object fallback) {
            this.id = id;
            this.type = type;
            this.title = title;
            this.description = description;
            this.fallback = fallback;
        }
    }

    /** Why something was refused, in words for the user. */
    public static final class Refused extends IOException {
        /** It asks for an api or a permission this build doesn't have. */
        public final boolean newer;

        Refused(String message) {
            this(message, false);
        }

        private Refused(String message, boolean newer) {
            super(message);
            this.newer = newer;
        }
    }

    public static JsManifest parse(byte[] bytes) throws Refused {
        JSONObject manifest = object(bytes, MAX_MANIFEST_BYTES);
        Object api = manifest.opt("api");
        require(isInt(api) && ((Number) api).longValue() >= 1, "\"api\" must be 1");
        if (((Number) api).longValue() > 1) throw new Refused("Needs a newer Spicetify", true);
        String name = text(manifest, "name", 50);
        String description = text(manifest, "description", 300);
        String version = text(manifest, "version", 20);
        Object script = manifest.opt("script");
        require(isPath(script), "\"script\" must be a path in the repository, without ..");
        Set<String> permissions = new LinkedHashSet<>();
        JSONArray declared = list(manifest, "permissions", Integer.MAX_VALUE);
        for (int i = 0; i < declared.length(); i++) {
            Object permission = declared.opt(i);
            if (!(permission instanceof String) || !PERMISSIONS.contains(permission)) {
                throw new Refused("Needs a newer Spicetify", true);
            }
            permissions.add((String) permission);
        }
        List<String> hosts = new ArrayList<>();
        JSONArray named = list(manifest, "hosts", 8);
        for (int i = 0; i < named.length(); i++) {
            require(isHost(named.opt(i)), "a host is not allowed");
            hosts.add(named.optString(i));
        }
        return new JsManifest(name, description, version, (String) script, permissions, hosts, menus(manifest),
                settings(manifest));
    }

    private static List<Menu> menus(JSONObject manifest) throws Refused {
        List<Menu> menus = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        JSONArray items = list(manifest, "menus", 4);
        for (int i = 0; i < items.length(); i++) {
            JSONObject menu = items.optJSONObject(i);
            require(menu != null && isItemId(menu.opt("id")), "a menu needs an \"id\" of [a-z0-9_]{1,32}");
            JSONArray on = menu.optJSONArray("on");
            require(on != null && on.length() > 0, "a menu's \"on\" must list track, artist or playlist");
            Set<String> kinds = new LinkedHashSet<>();
            for (int k = 0; k < on.length(); k++) {
                Object kind = on.opt(k);
                require("track".equals(kind) || "artist".equals(kind) || "playlist".equals(kind),
                        "a menu's \"on\" must list track, artist or playlist");
                kinds.add((String) kind);
            }
            String title = text(menu, "title", 40);
            if (ids.add(menu.optString("id"))) menus.add(new Menu(menu.optString("id"), kinds, title));
        }
        return menus;
    }

    private static List<Setting> settings(JSONObject manifest) throws Refused {
        List<Setting> settings = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        JSONArray items = list(manifest, "settings", 20);
        for (int i = 0; i < items.length(); i++) {
            JSONObject setting = items.optJSONObject(i);
            require(setting != null && isItemId(setting.opt("id")), "a setting needs an \"id\" of [a-z0-9_]{1,32}");
            Object type = setting.opt("type");
            require("toggle".equals(type) || "text".equals(type) || "button".equals(type),
                    "a setting's \"type\" must be toggle, text or button");
            String title = text(setting, "title", 60);
            Object about = setting.opt("description");
            require(isAbsent(about) || about instanceof String && ((String) about).length() <= 200,
                    "a setting's \"description\" must be text of at most 200 characters");
            Object fallback = setting.opt("default");
            if (!isAbsent(fallback) && "toggle".equals(type)) {
                require(fallback instanceof Boolean, "a toggle setting's \"default\" must be true or false");
            }
            if (!isAbsent(fallback) && "text".equals(type)) {
                require(fallback instanceof String && ((String) fallback).length() <= 2000,
                        "a text setting's \"default\" must be text of at most 2000 characters");
            }
            Object value = "toggle".equals(type) ? Boolean.TRUE.equals(fallback)
                    : "text".equals(type) ? (fallback instanceof String ? fallback : "") : null;
            if (ids.add(setting.optString("id"))) {
                settings.add(new Setting(setting.optString("id"), (String) type, title,
                        about instanceof String ? oneLine((String) about) : null, value));
            }
        }
        return settings;
    }

    /** The permissions and hosts the user turned on. Java enforces these, never the manifest on disk. */
    public static final class Grant {
        public final Set<String> permissions;
        public final List<String> hosts;

        private Grant(Set<String> permissions, List<String> hosts) {
            this.permissions = Collections.unmodifiableSet(permissions);
            this.hosts = Collections.unmodifiableList(hosts);
        }

        public static Grant of(JsManifest manifest) {
            return new Grant(new LinkedHashSet<>(manifest.permissions), new ArrayList<>(manifest.hosts));
        }

        /** Whether it already allows all {@code manifest} asks for; an update asking for more waits. */
        public boolean covers(JsManifest manifest) {
            if (!permissions.containsAll(manifest.permissions)) return false;
            for (String host : manifest.hosts) if (!JsManifest.covers(hosts, host)) return false;
            return true;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("permissions", new JSONArray(permissions)).put("hosts", new JSONArray(hosts));
        }

        /** Keeps only what a manifest could ask for, so a damaged file can't widen a grant. */
        static Grant fromJson(JSONObject saved) {
            Set<String> permissions = new LinkedHashSet<>();
            List<String> hosts = new ArrayList<>();
            JSONArray granted = saved.optJSONArray("permissions");
            for (int i = 0; granted != null && i < granted.length(); i++) {
                if (PERMISSIONS.contains(granted.optString(i))) permissions.add(granted.optString(i));
            }
            JSONArray named = saved.optJSONArray("hosts");
            for (int i = 0; named != null && i < named.length(); i++) {
                if (isHost(named.opt(i))) hosts.add(named.optString(i));
            }
            return new Grant(permissions, hosts);
        }
    }

    /** Where an extension's files are: its registry entry, or what an author typed. */
    public static final class Source {
        public final String id;
        public final String repo;
        final String branch;
        /** The manifest's folder, or null for the repository's root. */
        final String dir;

        private Source(String id, String repo, String branch, String dir) {
            this.id = id;
            this.repo = repo;
            this.branch = branch;
            this.dir = dir;
        }

        /** {@code repo}'s owner, as "Community, by" names it. */
        public String owner() {
            return repo.substring(0, repo.indexOf('/'));
        }

        /**
         * {@code name} as toasts, sheets and menu rows show it. A manifest can rename an extension to anything
         * after review, even "Spotify" or nothing, so the owner from the registry entry always follows.
         */
        public String label(String name) {
            return (PADDING.matcher(name).replaceAll(" ").trim() + " (by " + owner() + ")").trim();
        }

        /** The folder on GitHub, for "Open on GitHub": at the branch, as {@link #url} reads it. */
        public String page() {
            return "https://github.com/" + repo + "/tree/refs/heads/" + branch + (dir == null ? "" : "/" + dir);
        }

        /** A file beside the manifest, at the branch, never a tag of the same name. */
        String url(String file) {
            return "https://raw.githubusercontent.com/" + repo + "/refs/heads/" + branch + "/"
                    + (dir == null ? "" : dir + "/") + file;
        }

        boolean sameFiles(Source other) {
            return repo.equals(other.repo) && branch.equals(other.branch) && Objects.equals(dir, other.dir);
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("id", id).put("repo", repo).put("branch", branch).putOpt("dir", dir);
        }

        /** A registry entry or a saved one, or null when it breaks a rule. {@code test} is only ever saved. */
        static Source of(JSONObject entry) {
            Object id = entry.opt("id");
            if (!(id instanceof String) || !ENTRY_ID.matcher((String) id).matches() && !TEST.equals(id)) return null;
            if (entry.has("dir") && !isPath(entry.opt("dir"))) return null;
            return checked((String) id, entry.opt("repo"), entry.opt("branch"), entry.optString("dir", null));
        }

        private static Source checked(String id, Object repo, Object branch, String dir) {
            if (!(repo instanceof String) || !REPO.matcher((String) repo).matches() || !isPath(branch)
                    || dir != null && !isPath(dir)) {
                return null;
            }
            for (String part : ((String) repo).split("/")) if (".".equals(part) || "..".equals(part)) return null;
            return new Source(id, (String) repo, (String) branch, dir);
        }
    }

    /** "owner/repo", optionally "/folder" and "@branch" (main by default), as an author types it; or null. */
    public static Source unlisted(String typed) {
        String text = typed.trim();
        int at = text.indexOf('@');
        String branch = at < 0 ? "main" : text.substring(at + 1);
        String[] parts = (at < 0 ? text : text.substring(0, at)).split("/", 3);
        if (parts.length < 2) return null;
        return Source.checked(TEST, parts[0] + "/" + parts[1], branch,
                parts.length < 3 || parts[2].isEmpty() ? null : parts[2]);
    }

    /**
     * The registry's valid entries, by id, in its order. An invalid entry is absent, and so is every entry
     * of an id used twice. Throws unless the file is a version 1 registry.
     */
    static Map<String, Source> registry(byte[] bytes) throws Refused {
        JSONObject root = object(bytes, MAX_REGISTRY_BYTES);
        Object version = root.opt("version");
        require(isInt(version) && ((Number) version).longValue() == 1, "not a version 1 registry");
        JSONArray entries = root.optJSONArray("extensions");
        require(entries != null && entries.length() <= MAX_ENTRIES, "\"extensions\" must be a list of at most 500");
        Map<String, Source> found = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            Source source = entry == null ? null : Source.of(entry);
            if (source == null || TEST.equals(source.id)) continue;
            if (seen.add(source.id)) found.put(source.id, source);
            else found.remove(source.id);
        }
        return found;
    }

    static boolean isHost(Object value) {
        if (!(value instanceof String) || ((String) value).length() > 253) return false;
        String host = (String) value;
        return isName(host.startsWith("*.") ? host.substring(2) : host);
    }

    /** A DNS name a grant or a request may use: two labels or more, never local, an address or Spotify's. */
    static boolean isName(String name) {
        if (!NAME.matcher(name).matches()) return false;
        for (String banned : BANNED_HOSTS) if (name.equals(banned) || name.endsWith("." + banned)) return false;
        return true;
    }

    /** Whether a pattern of {@code granted} covers {@code host}: *.a.b covers the names below a.b, not a.b. */
    static boolean covers(Collection<String> granted, String host) {
        for (String pattern : granted) {
            if (pattern.equals(host) || pattern.startsWith("*.") && host.endsWith(pattern.substring(1))) return true;
        }
        return false;
    }

    /** The rule for script, branch and dir. */
    static boolean isPath(Object value) {
        return value instanceof String && PATH.matcher((String) value).matches()
                && !((String) value).contains("..") && !((String) value).startsWith("/");
    }

    /** Bytes as strict UTF-8: a malformed byte is an error, not a replacement character. */
    static String utf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    /** A JSON object from untrusted bytes: strict UTF-8, a BOM is fine, nothing after it. */
    static JSONObject object(byte[] bytes, int max) throws Refused {
        require(bytes.length <= max, "it is over " + max / 1024 + " KiB");
        try {
            String text = utf8(bytes);
            JSONTokener tokener = new JSONTokener(text.startsWith("\ufeff") ? text.substring(1) : text);
            Object value = tokener.nextValue();
            require(value instanceof JSONObject && tokener.nextClean() == 0, "it isn't a JSON object");
            return (JSONObject) value;
        } catch (JSONException | CharacterCodingException | StackOverflowError e) {
            // StackOverflowError: JSON nested deeper than the parser's stack.
            throw new Refused("it isn't valid UTF-8 JSON");
        }
    }

    private static boolean isInt(Object value) {
        return value instanceof Integer || value instanceof Long;
    }

    private static boolean isItemId(Object value) {
        return value instanceof String && ITEM_ID.matcher((String) value).matches();
    }

    private static boolean isAbsent(Object value) {
        return value == null || value == JSONObject.NULL;
    }

    /** An optional list; JSON null counts as absent. */
    private static JSONArray list(JSONObject object, String key, int limit) throws Refused {
        Object value = object.opt(key);
        if (isAbsent(value)) return new JSONArray();
        require(value instanceof JSONArray && ((JSONArray) value).length() <= limit,
                "\"" + key + "\" must be a list of at most " + limit);
        return (JSONArray) value;
    }

    /** A required string, not blank and at most {@code limit} long, as one line. */
    private static String text(JSONObject object, String key, int limit) throws Refused {
        Object value = object.opt(key);
        require(value instanceof String && !oneLine((String) value).isEmpty() && !isBlank((String) value),
                "\"" + key + "\" is missing");
        require(((String) value).length() <= limit, "\"" + key + "\" is over " + limit + " characters");
        return oneLine((String) value);
    }

    /** Blank as Python's strip(), which the registry check uses, sees it. */
    private static boolean isBlank(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != '\u0085') return false;
        }
        return true;
    }

    static String oneLine(String value) {
        return UNSEEN.matcher(value).replaceAll(" ").trim();
    }

    private static void require(boolean condition, String message) throws Refused {
        if (!condition) throw new Refused(message);
    }
}
