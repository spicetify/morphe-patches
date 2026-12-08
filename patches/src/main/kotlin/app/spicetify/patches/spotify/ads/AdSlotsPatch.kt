package app.spicetify.patches.spotify.ads

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import app.spicetify.patches.spotify.settings.enableSetting
import app.spicetify.patches.spotify.settings.settingsPatch
import app.spicetify.patches.spotify.spotifyCompatibility
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

/**
 * Every ad slot request in Spotify 9.2.4.2644 goes through one static method, `Lp/e5d1;->a`. Its callers pass a
 * slot (`Lp/hx0;`, an id such as "preroll" or "app-open") and an action (`Lp/v3d1;`: "now", "fetch" or "clear").
 * It builds a `Lp/kdr0;` job that sends the request to Spotify's native ad service, and returns `Lp/x3d1;->a`
 * when that service has no ad. This patch makes the method return that same value for "now" and "fetch" before
 * any request is sent. "clear" is left alone so Spotify can still empty its slots.
 *
 * These class names are obfuscated and specific to this build. The patch checks the shape of each class it relies
 * on and throws a PatchException with the name of the one that changed, instead of patching something else.
 * It has not been built or run on a device; see AD_SLOTS.md.
 */
private const val DISPATCHER = "Lp/e5d1;"
private const val SLOT = "Lp/hx0;"
private const val ACTION = "Lp/v3d1;"
private const val NO_AD = "Lp/x3d1;"
private const val REQUEST_JOB = "Lp/kdr0;"
private const val EXTENSION_AD_SLOTS = "Lapp/spicetify/extension/spotify/ads/AdSlots;"

@Suppress("unused")
val adSlotsPatch = bytecodePatch(
    name = "Block ad slot requests",
    description = "Stops Spotify from requesting ads for its ad slots, including audio and app-open slots. " +
        "Experimental and untested on a device: it may not stop audio ads, and Spotify may behave differently " +
        "when no ad is returned. Turn it off in Spicetify settings if playback misbehaves.",
    default = false,
) {
    compatibleWith(spotifyCompatibility)
    dependsOn(settingsPatch)

    execute {
        fun requireClass(type: String) = classDefByOrNull(type)
            ?: throw PatchException("Spotify ad slot code changed: missing $type. Use the verified Spotify 9.2.4.2644 APK.")

        fun requireStringField(type: String, name: String) {
            val found = requireClass(type).fields.any { it.name == name && it.type == "Ljava/lang/String;" }
            if (!found) throw PatchException("Spotify ad slot code changed: $type has no String field $name.")
        }

        requireStringField(SLOT, "a")      // slot id, for example "preroll"
        requireStringField(ACTION, "a")    // action value: "now", "fetch" or "clear"
        requireClass(REQUEST_JOB)
        requireClass(NO_AD).fields.singleOrNull {
            it.name == "a" && it.type == NO_AD && AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Spotify ad slot code changed: $NO_AD has no static field a.")

        val method = mutableClassDefBy(DISPATCHER).methods.singleOrNull {
            it.name == "a"
                && AccessFlags.STATIC.isSet(it.accessFlags)
                && it.returnType == "Ljava/lang/Object;"
                && it.parameterTypes == listOf(DISPATCHER, SLOT, ACTION, "Ljava/util/Map;", "Lp/gnn;", "I")
        } ?: throw PatchException("Expected the ad slot dispatcher $DISPATCHER->a. Use the verified Spotify 9.2.4.2644 APK.")

        val implementation = method.implementation
            ?: throw PatchException("$DISPATCHER->a has no code.")
        val instructions = implementation.instructions.toList()

        // The dispatcher fills in default arguments, then starts the request job. Both are present only in the
        // method this patch was written for.
        val strings = instructions.mapNotNull { ((it as? ReferenceInstruction)?.reference as? StringReference)?.string }
        val types = instructions.mapNotNull { ((it as? ReferenceInstruction)?.reference as? TypeReference)?.type }
        if ("sponsored_context_switch" !in strings || REQUEST_JOB !in types) {
            throw PatchException("$DISPATCHER->a no longer builds the ad slot request job.")
        }

        val first = method.getInstruction(0)
        if (first.opcode != Opcode.AND_INT_LIT8) {
            throw PatchException("$DISPATCHER->a no longer starts by applying default arguments.")
        }
        // The hook writes v0 and v1 before the original code runs, so they must be locals, not parameters.
        val parameterRegisters = method.parameterTypes.fold(0) { count, type ->
            count + if (type == "J" || type == "D") 2 else 1
        }
        if (implementation.registerCount < parameterRegisters + 2) {
            throw PatchException("$DISPATCHER->a has no free registers for its hook.")
        }

        // p1 is the slot and p2 the action. A null for either runs Spotify's code unchanged.
        method.addInstructionsWithLabels(0, """
            if-eqz p1, :proceed
            if-eqz p2, :proceed
            iget-object v0, p1, $SLOT->a:Ljava/lang/String;
            iget-object v1, p2, $ACTION->a:Ljava/lang/String;
            invoke-static {v0, v1}, $EXTENSION_AD_SLOTS->suppress(Ljava/lang/String;Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :proceed
            sget-object v0, $NO_AD->a:$NO_AD
            return-object v0
        """.trimIndent(), ExternalLabel("proceed", first))

        enableSetting("blockAdSlots")
    }
}
