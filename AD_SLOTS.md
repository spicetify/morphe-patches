# Block ad slot requests

An experimental patch for Spotify 9.2.4.2644 that stops the app from asking its ad service for ads. It is off by
default and **has not been built or run on a device**. Treat it as a draft until the checklist below passes.

## Relation to the Adblockify desktop extension

Adblockify runs in the desktop client's web layer (`Spicetify.Platform`, webpack module lookup, DOM and CSS). None of
that exists on Android, so no code was ported. The idea that carries over is "make the ad slots report no ad". It
is applied here to Spotify's own Android bytecode. These Adblockify behaviors have **no equivalent** in this patch:
overriding product state to premium, fake playtime, pointing ad endpoints at localhost, and hiding upsell UI with CSS.

## How it works

All ad slot requests in 9.2.4.2644 pass through one static method, `Lp/e5d1;->a(Lp/e5d1;, Lp/hx0;, Lp/v3d1;,
Ljava/util/Map;, Lp/gnn;, I)Ljava/lang/Object;`.

| Class | Meaning | Checked in the dex |
| --- | --- | --- |
| `Lp/hx0;` | A slot. String field `a` is its id: `preroll`, `stream`, `marquee`, `sponsored-playlist`, `app-open`, `embedded-npv`, `now-playing-bar`, and others. | yes |
| `Lp/v3d1;` | The action. String field `a` is `now`, `fetch`, `clear` or `clear_all`. | yes |
| `Lp/kdr0;` | The job that sends the request to Spotify's native ad service (`Slots` Esperanto RPC). | yes |
| `Lp/x3d1;` | The "nothing" result. `kdr0.g` returns `x3d1.a` when no ad was prepared or triggered. It implements `Lp/y3d1;`, the type callers cast to. | yes |

The patch inserts a hook at the start of `e5d1.a`. It reads the slot id and action string, and asks
`AdSlots.suppress(slot, action)`. When that returns true, the method returns `x3d1.a` at once, which is the
value Spotify already receives when the ad service has nothing. Requests with action `clear` or `clear_all` are never
suppressed. Only the `app-open`, `preroll` and `marquee` slots are answered, because their callers were traced.
An earlier build answered every slot, and on a phone Home then showed "Something went wrong", so all other slots
now run normally. The **Block ad slot requests** switch in Spicetify settings is
read on every request and needs no restart.

Callers seen in the dex: `rt0.c` and `p4j0` check the result against `x3d1`, and `rt0.g` and `da2.c` ignore it, so
the returned value is one they already handle. `by0.e` also calls the dispatcher; its use of the result was **not**
examined.

## Compatibility checks

The patch is `compatibleWith(spotifyCompatibility)`, so Morphe only offers it for 9.2.4.2644. Before patching, it
checks each class and field above, that `e5d1.a` is the only static method with that name and signature, that it
builds the `sponsored_context_switch` request with `kdr0`, that it starts with the default-argument check, and that
it has two free registers. A failed check throws a `PatchException` naming the class that changed. Class names are
obfuscated per build, so a new Spotify version needs the names re-found.

`scripts/verify_ad_slots.py` repeats these checks on the stock dex files:

```
pip install androguard
unzip Spotify.apkm -d apkm && unzip apkm/base.apk 'classes*.dex' -d dex
python3 -I scripts/verify_ad_slots.py dex
```

Result on 9.2.4.2644: all 19 checks pass. This reads the dex only; it proves the shapes, not the behavior.

## What has and has not been tested

Done:

- The structural checks above, against the real 9.2.4.2644 `classes.dex` through `classes14.dex`.
- The decision logic in `AdSlots.suppress()`, with a stub for the settings class.

Not done, because the build needs Gradle dependencies the author's environment could not download:

- Compiling `AdSlotsPatch.kt` and the extension, and running `AdSlotsTest` (Robolectric).
- Applying the patch with Morphe Manager or the CLI.
- Everything on a device: clean and modified installs, startup, Home, playlists, starting and switching tracks,
  background playback, returning from the background, repeated sessions, and whether ads actually stop.

To validate, build (see CONTRIBUTING.md), patch the stock 9.2.4.2644 APK, and run through the list above with the
switch on and then off. Report a crash with `adb logcat`.

## Limitations

- Audio ads may not stop. Java code requests only some slots (`preroll`, `app-open`, `marquee`); in-stream audio ads
  are probably decided natively, and ads can be chosen on Spotify's servers. Nothing here changes either.
- It does not change product state, remove upgrade prompts, or hide ad UI. Use the other ad patches for those.
- It will not work on any other Spotify version without finding the classes again.
- Blocking ads violates Spotify's terms of service. Use it at your own risk.

## Spotify 9.2.8.2982 (experimental)

The patch also recognises 9.2.8.2982, with its own class names:

| 9.2.4.2644 | 9.2.8.2982 | Role |
| --- | --- | --- |
| `Lp/e5d1;->a` | `Lp/zze1;->a` | the dispatcher the hook goes into |
| `Lp/hx0;` | `Lp/jx0;` | the slot |
| `Lp/v3d1;` | `Lp/rye1;` | the action |
| `Lp/x3d1;` | `Lp/tye1;` | the "no ad" value |
| `Lp/y3d1;` | `Lp/uye1;` | the type callers cast results to |
| `Lp/kdr0;` | `Lp/pre1;` | the request job |

`python3 -I scripts/verify_ad_slots.py DIR 9.2.8.2982` passed all 19 structural checks on the dex files from that
build. As on 9.2.4.2644, nothing has been run on a device, and the effect on audio ads is unknown.

### Which patch to use

- **Block ad slot requests** has the Spicetify settings switch and needs the Spicetify settings patch, which only
  works on Spotify 9.2.4.2644. On 9.2.8.2982 it fails with "Spotify settings ABI changed".
- **Block ad slot requests (no settings)** has no switch and is always on. It does not use the settings patch, so
  it is the one to select on 9.2.8.2982. Select it on its own, not together with other Spicetify patches.
