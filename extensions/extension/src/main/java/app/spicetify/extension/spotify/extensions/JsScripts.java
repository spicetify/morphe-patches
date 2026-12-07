package app.spicetify.extension.spotify.extensions;

import android.util.Base64;
import java.nio.charset.StandardCharsets;

/**
 * The sandbox's own JavaScript: the host page, each worker's prelude and the start-up probe.
 * {@code scripts/test-js-sandbox.mjs} runs these text blocks, so they use no backslashes.
 */
final class JsScripts {
    /** Where the page pretends to be; the CSP blocks every load from there too. */
    static final String BASE_URL = "https://sandbox.spicetify.invalid/";
    static final String CSP = "default-src 'none'; script-src 'unsafe-inline'; worker-src data:";
    /** The host page's reason for a flood, which stops that worker for good. */
    static final String FLOOD = "Sent too many messages";
    /** The probe's key, which no extension id can be. */
    static final String PROBE_KEY = "!probe";

    /** The page: starts, stops and relays the workers. Its keys are its own, so a script can't use another's. */
    static final String HOST = """
            "use strict";
            const workers = new Map();

            function stop(key) {
              const entry = workers.get(key);
              if (!entry) return;
              workers.delete(key);
              entry.worker.terminate();
            }

            function flooded(key, entry) {
              const now = performance.now();
              if (now - entry.since >= 1000) {
                entry.since = now;
                entry.count = 0;
              }
              if (++entry.count <= 1000) return false;
              stop(key);
              SpicetifyHost.failed(key, "Sent too many messages");
              return true;
            }

            function start(key, url) {
              stop(key);
              let worker;
              try {
                worker = new Worker(url);
              } catch (error) {
                SpicetifyHost.failed(key, String(error).slice(0, 200));
                return;
              }
              const entry = { worker, since: 0, count: 0 };
              workers.set(key, entry);
              worker.onmessage = ({ data }) => {
                if (workers.get(key) !== entry || flooded(key, entry)) return;
                if (typeof data === "string" && data.length <= 1048576) SpicetifyHost.message(key, data);
              };
              worker.onerror = (event) => {
                event.preventDefault();
                if (workers.get(key) !== entry || flooded(key, entry)) return;
                SpicetifyHost.failed(key, String(event.message || "Script error").slice(0, 200));
              };
            }

            function deliver(key, message) {
              const entry = workers.get(key);
              if (entry) entry.worker.postMessage(message);
            }
            """;

    /** Runs before the author's script in its worker: the spicetify API over messages. */
    static final String PRELUDE = """
            (() => {
              "use strict";
              // A nested data: worker would run fetched text, as eval would; WebTransport may skip the CSP; and
              // no two extensions need a channel between them.
              for (const name of ["Worker", "SharedWorker", "WebTransport", "BroadcastChannel"]) delete self[name];
              const post = self.postMessage.bind(self);
              const stringify = JSON.stringify;
              const send = (message) => post(stringify(message));
              const handlers = new Map([["settings", []], ["state", []], ["menu", []], ["button", []]]);
              const latest = new Map();
              const pending = new Map();
              const waiting = [];
              let calls = 0;
              let sending = 0;

              const report = (error) => send({ error: String((error && error.message) || error).slice(0, 200) });

              // Java stops a worker with over 4 MiB of messages waiting, so big calls take turns.
              const pump = () => {
                while (pending.size < 8 && waiting.length
                    && (!sending || sending + waiting[0].message.length <= 3145728)) {
                  const call = waiting.shift();
                  sending += call.message.length;
                  pending.set(call.number, call);
                  post(call.message);
                }
              };

              const request = (method, args) => new Promise((resolve, reject) => {
                const number = ++calls;
                let message;
                try {
                  message = stringify({ call: number, method, args });
                } catch (error) {
                  reject(new Error(method + ": " + error.message));
                  return;
                }
                // The host page drops anything longer, so it's refused here instead of waiting forever.
                if (message.length > 1048576) {
                  reject(new Error(method + ": the call is over 1 MiB"));
                  return;
                }
                waiting.push({ number, message, resolve, reject });
                pump();
              });

              const run = (handler, data) => {
                try {
                  const result = handler(data);
                  if (result && typeof result.then === "function") result.then(null, report);
                } catch (error) {
                  report(error);
                }
              };

              self.addEventListener("message", ({ data: message }) => {
                if (message.reply !== undefined) {
                  const call = pending.get(message.reply);
                  if (!call) return;
                  pending.delete(message.reply);
                  sending -= call.message.length;
                  if (message.error !== undefined) call.reject(new Error(message.error));
                  else call.resolve(message.ok);
                  pump();
                } else if (message.event !== undefined) {
                  if (message.event === "settings" || message.event === "state") latest.set(message.event, message.data);
                  for (const handler of handlers.get(message.event) || []) run(handler, message.data);
                  send({ ack: true, seq: message.seq });
                } else if (message.ping !== undefined) {
                  send({ ack: true, seq: message.seq });
                }
              });
              self.addEventListener("error", (event) => {
                event.preventDefault();
                report(event.message);
              });
              self.addEventListener("unhandledrejection", (event) => {
                event.preventDefault();
                report(event.reason);
              });

              self.spicetify = {
                on(name, handler) {
                  const list = handlers.get(name);
                  if (!list || typeof handler !== "function") throw new Error("spicetify.on: no event " + name);
                  list.push(handler);
                  // Added late, such as after reading storage: it still gets the current settings or state.
                  if (latest.has(name)) Promise.resolve().then(() => run(handler, latest.get(name)));
                },
                player: {
                  next: (uid) => request("player.next", [uid]),
                  play: (uri, skipToUri) => request("player.play", [uri, skipToUri]),
                  playOrder: (contextUri, trackUris) => request("player.playOrder", [contextUri, trackUris]),
                },
                library: {
                  list: () => request("library.list", []),
                  tracks: (uri, offset, limit) => request("library.tracks", [uri, offset, limit]),
                },
                catalog: { lookup: (uris) => request("catalog.lookup", [uris]) },
                storage: {
                  get: (key) => request("storage.get", [key]),
                  set: (key, value) => request("storage.set", [key, value]),
                },
                ui: {
                  toast: (text) => request("ui.toast", [text]),
                  status: (text) => request("ui.status", [text]),
                  sheet: (options) => request("ui.sheet", [options]),
                  open: (url) => request("ui.open", [url]),
                  copy: (text) => request("ui.copy", [text]),
                },
                fetch: (url) => request("fetch", [url]),
              };
              send({ ready: true });
            })();
            """;

    /**
     * Checks that a worker here can't run strings as code, reach the network or storage, or see Java, and
     * that what the prelude removes stays removed. It posts what it could do, and no extension runs unless
     * that's nothing.
     */
    static final String PROBE = """
            (async () => {
              const open = [];
              for (const name of ["Worker", "SharedWorker", "WebTransport", "BroadcastChannel"]) {
                delete self[name];
                if (name in self) open.push(name);
              }
              try { (0, eval)("1"); open.push("eval"); } catch (error) {}
              try { await import("data:text/javascript,1"); open.push("import"); } catch (error) {}
              try { new Function("return 1")(); open.push("Function"); } catch (error) {}
              try { importScripts("data:text/javascript,1"); open.push("importScripts"); } catch (error) {}
              try { await fetch("data:,x"); open.push("fetch"); } catch (error) {}
              try {
                await new Promise((resolve, reject) => {
                  const request = indexedDB.open("probe");
                  request.onsuccess = resolve;
                  request.onerror = reject;
                });
                open.push("IndexedDB");
              } catch (error) {}
              if (typeof SpicetifyHost !== "undefined") open.push("SpicetifyHost");
              postMessage(JSON.stringify({ probe: open }));
            })();
            """;

    private JsScripts() {}

    /** The host page, which starts by probing the sandbox. */
    static String page() {
        return "<!doctype html><meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"" + CSP
                + "\"><script>" + HOST + "start(\"" + PROBE_KEY + "\", \"" + url(PROBE.getBytes(StandardCharsets.UTF_8))
                + "\");</script>";
    }

    /** The worker for one extension: the prelude, then its script, as one base64 data: URL. */
    static String worker(byte[] script) {
        byte[] prelude = (PRELUDE + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] source = new byte[prelude.length + script.length];
        System.arraycopy(prelude, 0, source, 0, prelude.length);
        System.arraycopy(script, 0, source, prelude.length, script.length);
        return url(source);
    }

    private static String url(byte[] source) {
        return "data:text/javascript;charset=utf-8;base64," + Base64.encodeToString(source, Base64.NO_WRAP);
    }
}
