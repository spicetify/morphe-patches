package app.spicetify.extension.spotify.extensions;

import android.content.Context;
import android.util.Log;
import java.io.IOException;

/** One ContextPlayer command a port sends, whose failure is told as the other extensions tell theirs. */
final class PlayerCommand {
    private PlayerCommand() {}

    /**
     * Sends {@code method} from the bridge thread and returns at once. Once Spotify takes it,
     * {@code done} runs there; otherwise extension {@code id}'s status and a Toast say
     * {@code failure} and why.
     */
    static void send(Context context, String id, String method, byte[] request, String failure, Runnable done) {
        Context app = context.getApplicationContext();
        PlayerBridge.Result answer = RandomSong.step(body -> {
            int error = Esperanto.parseResult(body);
            if (error == Esperanto.FORBIDDEN) throw new IOException("Spotify refused it");
            if (error != Esperanto.OK) throw new IOException("Spotify answered error " + error);
            done.run();
        }, (reason, e) -> {
            Log.w("Spicetify", failure + ": " + reason, e);
            RandomSong.tell(app, id, failure + ": " + reason);
        });
        PlayerBridge.post(() -> PlayerBridge.call(Esperanto.CONTEXT_PLAYER, method, request, answer));
    }
}
