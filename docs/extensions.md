# Writing JavaScript extensions for Android

An extension is a manifest, `spicetify-android.json`, and one JavaScript file in your own public
GitHub repository. Spotify runs it in a sandbox with a small API. A pull request that adds it to
[`registry/extensions.json`](../registry/extensions.json) lists it in the Spicetify Marketplace.
After that your pushes reach users without a pull request or a repatch, and removing the entry
turns the extension off on devices.

Users need the **Spicetify extensions** patch and Android 8 or later.

- [Publish](#publish)
- [What gets rejected](#what-gets-rejected)
- [Manifest](#manifest-spicetify-androidjson)
- [Permissions](#permissions)
- [API](#api-v1)
- [Updates and removal](#updates-and-removal)
- [What isn't protected](#what-isnt-protected)

## Publish

1. Put `spicetify-android.json` and your script in a public repository.
2. Try it on your phone: in the Marketplace's **Extensions** tab, tap **Test an unlisted
   extension** and type `owner/repo`, adding `/folder` or `@branch` if you need them (the branch
   defaults to `main`). One unlisted extension runs at a time, until Spotify restarts. There's no
   console on a phone, so report what's happening with `spicetify.ui.status`.
3. Add your entry to [`registry/extensions.json`](../registry/extensions.json), with a `chore:`
   commit message, which releases nothing.
4. Open a pull request with the extension template, by adding `template=extension.md` to the
   compare URL:

   ```
   https://github.com/spicetify/morphe-patches/compare/main...YOUR-NAME:YOUR-BRANCH?quick_pull=1&template=extension.md
   ```

After the merge, pushing to your branch updates users.

### Registry entry

```json
{
  "version": 1,
  "extensions": [
    { "id": "skip-short", "repo": "someone/skip-short", "repoId": 123456789, "branch": "main" },
    { "id": "weighted", "repo": "someone/tools", "repoId": 234567890, "branch": "main", "dir": "android/weighted" }
  ]
}
```

| Field | Rule |
|---|---|
| `id` | matches `[a-z0-9-]{3,40}`, unique, and not `test` |
| `repo` | `owner/name` |
| `repoId` | GitHub's number for the repository: `gh api repos/OWNER/REPO --jq .id` |
| `branch` | follows the path rule of `script` |
| `dir` | optional: the manifest's folder, with the same path rule |

The file is at most 256 KiB and 500 entries. The app treats an invalid entry as absent, so the
extension turns off.

`scripts/check-registry.py` runs on your pull request. It checks the entry, compares `repoId` with
GitHub's, and reads your manifest and script. It doesn't run them. It runs again every day for
every entry, and fails when a listed repository has been renamed, transferred or deleted, or its
manifest or script no longer passes.

## What gets rejected

An extension is rejected, or removed later, for:

- Blocking, skipping, muting or hiding ads, or unlocking Premium features.
- Downloading, recording or exporting audio, or helping something else do it.
- Collecting user data: analytics, telemetry, or sending what the user plays, saves or types
  anywhere. A lookup that needs a song or artist name is fine when the description says so.
- Playing music the user didn't ask for, or promoting tracks or artists.
- Asking for passwords, tokens or payment details, or imitating Spotify's or Spicetify's messages.
- Minified, obfuscated or server-driven code.
- Hosts the feature doesn't need.

The reviewer goes through this list:

- [ ] It changes only `registry/extensions.json`: a pull request runs its own copy of the registry
      workflow, so one that edits it can pass anything.
- [ ] CI's registry check passes.
- [ ] I can read the whole script.
- [ ] Each permission and host is needed for what the description says, and I know who runs each
      host.
- [ ] Every `fetch` and `ui.open` sends only what the feature needs.
- [ ] No ads, audio, credentials or hidden behavior.
- [ ] Menu and setting titles are honest.
- [ ] I tried it on a phone, or the author attached a recording.

## Manifest: `spicetify-android.json`

It sits in your repository, beside the script.

```json
{
  "api": 1,
  "name": "Skip short songs",
  "description": "Skips songs shorter than you choose.",
  "version": "1.0.0",
  "script": "main.js",
  "permissions": ["player.read", "player.control"],
  "hosts": [],
  "menus": [{ "id": "keep", "on": ["track"], "title": "Never skip this song" }],
  "settings": [{ "id": "shortest", "type": "text", "title": "Shortest song (seconds)", "default": "60" }]
}
```

| Field | Required | Rule |
|---|---|---|
| `api` | yes | `1` |
| `name`, `description`, `version` | yes | up to 50, 300 and 20 characters |
| `script` | yes | relative path under the manifest's folder, only `A-Z a-z 0-9 . _ / -`, no `..`; UTF-8, up to 512 KiB |
| `permissions` | no | from `player.read`, `player.control`, `library.read` |
| `hosts` | no | up to 8 lowercase names of two labels or more, `*.` allowed in front. No IP addresses, ports, `localhost`, `.local`, `.internal`, `.lan`, `.home.arpa`, or Spotify's domains (`spotify.com`, `spotify.net`, `spoti.fi`, `spotify.link`, `spotify.app.link`, `spotify-alternate.app.link`, `spotify.test-app.link`, `spotify-alternate.test-app.link`, `scdn.co`, `spotifycdn.com`) |
| `menus` | no | up to 4: `id`, `on` (a list of `track`, `artist`, `playlist`), `title` up to 40 |
| `settings` | no | up to 20: `id`, `type` (`toggle`, `text`, `button`), `title` up to 60, `description` up to 200, `default`; text values up to 2,000 |

The file is at most 16 KiB. Menu and setting ids match `[a-z0-9_]{1,32}`. Unknown keys are ignored.
An unknown permission or a higher `api` means "Needs a newer Spicetify": the extension can't be
installed, and as an update it isn't applied.

## Permissions

Before an extension is turned on, the user sees what it asks for:

| You declare | The user reads |
|---|---|
| `player.read` | See what you're playing |
| `player.control` | Skip songs, and play music when you tap its items |
| `library.read` | Read your playlists, albums and Liked Songs |
| each host | Connect to `<host>` |
| menus (shown, not a permission) | Add items to song, artist or playlist menus |

With any host it adds: "It can send what it sees to these sites."

The app keeps the permissions and hosts the user turned on and enforces those, not your latest
manifest. An update that adds a permission, or a host the granted patterns don't cover, waits: the
old version keeps running and the extension's sheet offers **Review update**.

## API v1

Your script is one classic script, with no modules. The global is `spicetify`, lowercase, so a
desktop script that expects `Spicetify` fails at once instead of half working.

It runs as a Web Worker with no DOM. There's no network except `spicetify.fetch`, no `eval`,
`Function` or `importScripts`, and no IndexedDB: store things with `spicetify.storage`.

```js
let shortest = 60;
spicetify.on("settings", (s) => { shortest = Number(s.shortest) || 60; });
spicetify.on("state", (s) => {
  if (!s.paused && !s.isEpisode && s.durationMs && s.durationMs < shortest * 1000) {
    spicetify.player.next(s.uid);
  }
});
```

### Events

`spicetify.on(name, handler)`.

| Event | Handler gets | When | Needs |
|---|---|---|---|
| `settings` | `{id: value}` | first of all at start, then after each change | |
| `state` | the state below | the current one at start, then each change | `player.read` |
| `menu` | `{id, uri}` | the user taps one of your menu items | |
| `button` | `id` | the user taps one of your settings buttons | |

The state:

```js
{ trackUri, uid, contextUri, albumUri, artistUris, title, durationMs,
  positionMs, positionAtMs, speed, paused, isEpisode, isAd, explicit, liked }
// position now = paused ? positionMs : positionMs + (Date.now() - positionAtMs) * speed
```

### Calls

All are under `spicetify.` and return a Promise, which rejects with an `Error` that says why.

| Call | Resolves to | Needs |
|---|---|---|
| `player.next(uid?)` | `true` if it skipped; `false` if `uid` isn't playing or that play is already skipped | `player.control` |
| `player.play(uri, skipToUri?)` | nothing | `player.control`, tap |
| `player.playOrder(contextUri, trackUris)` | nothing | `player.control`, tap |
| `library.list()` | `[{uri, name, type}]`, type `liked`, `playlist` or `album` | `library.read` |
| `library.tracks(uri, offset = 0, limit = 500)` | `{total, uris}` of a playlist, album or Liked Songs, playable songs only | `library.read` |
| `catalog.lookup(uris)` | a list of the objects below; URIs Spotify doesn't know are left out | |
| `storage.get(key)` | the value, or `null` | |
| `storage.set(key, value)` | nothing; `null` removes | |
| `ui.toast(text)` | nothing; the toast reads "Name (by owner): text" | |
| `ui.status(text)` | nothing | |
| `ui.sheet({title, message, rows})` | the tapped row's `id`, or `null` | tap |
| `ui.open(url)` | nothing; `https` on a declared host, or a `spotify:` item URI kept inside Spotify | tap |
| `ui.copy(text)` | nothing | tap |
| `fetch(url)` | `{status, text}` | declared host |

`catalog.lookup` takes up to 100 tracks, up to 50 albums, or one artist:

- track: `{uri, name, artists, artistUris, album, durationMs, isrc}`
- album: `{uri, name, releaseDate, trackUris}`
- artist: `{uri, name, albumUris}`

A sheet row is `{id?, title, description?}`. A row with an `id` can be tapped, and one without is
text. Sheets have no text fields, and the app puts your extension's name and owner, "Name (by
owner)", under the title. Menu rows carry the same, so a rename can't hide who wrote it.

Limits: 200 sheet rows, 60 characters of sheet title, 500 of message, 100 per row title, 200 per
row description. 200 characters for `toast` and `status`, 10,000 for `copy`. 10,000 tracks per
`playOrder`. 5 MiB of storage per extension in up to 10,000 keys, each up to 100 characters. One
toast per 3 seconds.

### Rules the app enforces

- **Permission.** A call without it is refused.
- **Tap.** Calls marked "tap" work only after the user tapped your menu item, settings button or
  sheet row. A tap allows one sheet, one open, one copy and one play, for 10 minutes, and only
  while Spotify is on screen. So no sheet, link, copy or `play` happens on its own. Skips, toasts
  and status lines need no tap.
- **Ads.** Every player call is refused while an ad plays, and before the first state arrives.
- **Guard.** 5 player calls in 10 seconds.
- **URIs.** Only track, album, artist, playlist, show, episode, chapter, clip and local URIs cross,
  in either direction. Liked Songs, in any form, is `spotify:playlist:37i9dQZF1F5p3rmiWPIYgZ`,
  `spotify:user:<name>:playlist:<id>` loses the user, and anything else becomes `null`. That keeps
  usernames and search terms out.
- **Staying responsive.** The app pings every 30 seconds. An extension that misses two answers in a
  row, 10 seconds each, is stopped until it's switched off and on, so never loop without yielding.
  A worker that sends over 1,000 messages in a second is stopped too, as is one that gets over
  4 MiB of messages ahead of the app, or lets 16 MiB of answers wait. A call whose arguments take
  over 1 MiB as JSON is refused: its promise rejects.

### Fetch

- `https` GET on port 443 to a granted host, with no user info in the URL.
- At most 3 redirects, each checked like the first URL.
- A name that resolves to a loopback, private, link-local or unique local address is refused, at
  each hop.
- No authorization header, no cookies, and a fixed User-Agent.
- 4 MiB per answer, 15 s to connect and to read, 60 s in all.
- One request at a time for each extension, 2 across all of them, and 60 a minute for each.
- Any HTTP status resolves. Network errors, caps and refusals reject.

### Not in v1

Seek, queue and playlist editing, resume on start, POST (so no scrobblers), the Web API, images,
text fields in sheets, and UI filter hooks.

## Updates and removal

Phones check for changes at start when the last check is over 6 hours old, then every 6 hours, and
when the Extensions tab loads or the user taps Refresh. For an extension that's on, a valid change
applies at the next start of Spotify, after the user's approval if it asks for more. A download
that fails or isn't valid keeps the current version.

Removing an entry, or changing its `repo`, `branch` or `dir`, stops the extension on devices, turns
it off and deletes its code and grant. What it stored stays on the phone. An online phone drops a
removed extension within 6 hours of the merge, plus a few minutes of GitHub's cache. An offline one
keeps running what it has.

## What isn't protected

- Review happens when an entry is added. Later pushes reach users without it, and a force push can
  erase what ran before from the repository's history.
- The ping only stops a script that stops answering. One that keeps yielding runs, and can use
  battery, for as long as it's on.
- The sandbox is as strong as the phone's WebView. Spotify's own web pages share its renderer
  process, so a Chromium renderer bug could let a script reach them.
