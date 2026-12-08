package app.spicetify.extension.spotify.ads;

import app.spicetify.extension.spotify.settings.PatchSettings;

/** Decides which of Spotify's ad slot requests the "Block ad slot requests" patch skips. */
public final class AdSlots {
    private AdSlots() {}

    /**
     * Slots that enforce free-tier playback limits rather than show an ad. Their names come from the slot list in
     * Spotify 9.2.4.2644. What Spotify does when they report nothing has not been tested, so they are left alone.
     */
    private static final String[] LIMIT_SLOTS = {"active-play-limit", "repeat-play", "on-demand-cap-reached"};

    /**
     * True when Spotify should be told there is no ad for this request instead of asking its ad service.
     * "now" shows an ad in the slot and "fetch" prepares one. Anything else, including "clear" and "clear_all",
     * runs normally so Spotify can still empty its slots. A null or empty slot or a null action runs normally too.
     * Before settings are initialized this returns false, so Spotify behaves as if the patch were not installed.
     */
    public static boolean suppress(String slot, String action) {
        if (slot == null || slot.isEmpty() || action == null) return false;
        if (!"now".equals(action) && !"fetch".equals(action)) return false;
        for (String limit : LIMIT_SLOTS) {
            if (limit.equals(slot)) return false;
        }
        return PatchSettings.blockAdSlotsEnabled();
    }
}
