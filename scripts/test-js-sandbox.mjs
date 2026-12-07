// Runs the host page, prelude and probe that JsScripts.java holds, against fake browser objects.
//     node scripts/test-js-sandbox.mjs
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const java = readFileSync(new URL("../extensions/extension/src/main/java/app/spicetify/extension/spotify/extensions/JsScripts.java", import.meta.url), "utf8");

// A Java text block's content. The scripts use no backslashes, so Java escapes can't change them.
function script(name) {
  const block = java.match(new RegExp(`String ${name} = """\\n([\\s\\S]*?)""";`));
  assert.ok(block, `no text block ${name}`);
  assert.ok(!block[1].includes("\\"), `${name} has a backslash`);
  return block[1];
}

const MiB = 1 << 20;

/** The prelude in a fake worker: what it posts, and a way to send it messages. */
function worker(authorScript = "", globals = {}) {
  const posted = [];
  const listeners = {};
  const self = {
    postMessage: (message) => posted.push(JSON.parse(message)),
    addEventListener: (type, listener) => (listeners[type] ??= []).push(listener),
    ...globals,
  };
  self.self = self;
  const context = vm.createContext(self);
  const result = vm.runInContext(script("PRELUDE") + "\n" + authorScript, context);
  const emit = (type, event) => (listeners[type] ?? []).forEach((listener) => listener(event));
  return {
    posted,
    context,
    result,
    receive: (data) => emit("message", { data }),
    emit,
    spicetify: self.spicetify,
    sent: (key) => posted.filter((message) => key in message),
  };
}

const settle = () => new Promise((resolve) => setImmediate(resolve));

test("the prelude says it's ready once the API is there", () => {
  const w = worker();
  assert.deepEqual(w.posted, [{ ready: true }]);
  assert.equal(typeof w.spicetify.player.next, "function");
  assert.equal(w.context.Spicetify, undefined, "only the lowercase global");
});

test("calls carry a number, the method and the arguments, and settle on the reply", async () => {
  const w = worker();
  const next = w.spicetify.player.next("uid-1");
  const tracks = w.spicetify.library.tracks("spotify:album:a");
  const [first, second] = w.sent("call");
  assert.deepEqual(first, { call: first.call, method: "player.next", args: ["uid-1"] });
  assert.deepEqual(second.args, ["spotify:album:a", null, null]);
  w.receive({ reply: first.call, ok: true });
  w.receive({ reply: second.call, error: "library.tracks: no" });
  assert.equal(await next, true);
  await assert.rejects(tracks, /library.tracks: no/);
});

test("eight calls are in flight and the rest wait their turn", async () => {
  const w = worker();
  const calls = Array.from({ length: 10 }, (_, i) => w.spicetify.storage.get(`k${i}`));
  assert.equal(w.sent("call").length, 8);
  w.receive({ reply: w.sent("call")[0].call, ok: null });
  assert.equal(w.sent("call").length, 9);
  assert.equal(await calls[0], null);
});

test("big calls take turns, so what's on its way stays under the cap Java stops a worker at", async () => {
  const w = worker();
  const value = "x".repeat(900_000);
  const calls = Array.from({ length: 5 }, (_, i) => w.spicetify.storage.set(`k${i}`, value));
  assert.equal(w.sent("call").length, 3, "3 MiB at most");
  w.receive({ reply: w.sent("call")[0].call, ok: null });
  assert.equal(w.sent("call").length, 4);
  w.receive({ reply: w.sent("call")[1].call, ok: null });
  assert.equal(w.sent("call").length, 5);
  await calls[0];
});

test("a call over 1 MiB rejects and takes no slot", async () => {
  const w = worker();
  const big = Array.from({ length: 8 }, () => w.spicetify.storage.set("k", "x".repeat(MiB)));
  for (const call of big) await assert.rejects(call, /over 1 MiB/);
  assert.equal(w.sent("call").length, 0);
  w.spicetify.storage.get("k");
  assert.equal(w.sent("call").length, 1, "all eight slots are still free");
  const exact = "x".repeat(MiB - '{"call":10,"method":"storage.set","args":["k",""]}'.length);
  w.spicetify.storage.set("k", exact);
  assert.equal(w.sent("call").length, 2, "exactly 1 MiB passes");
});

test("a value JSON can't hold rejects", async () => {
  const w = worker();
  const loop = {};
  loop.self = loop;
  await assert.rejects(w.spicetify.storage.set("k", loop), /storage.set/);
  assert.equal(w.sent("call").length, 0);
});

test("events and pings are acknowledged once the handler returns, even when it throws", async () => {
  const w = worker();
  const heard = [];
  w.spicetify.on("state", (state) => {
    heard.push(state.uid, w.sent("ack").length);
    throw new Error("boom");
  });
  w.receive({ event: "state", data: { uid: "u" }, seq: 1 });
  w.receive({ ping: true, seq: 2 });
  assert.deepEqual(heard, ["u", 0], "the handler ran before its ack");
  assert.deepEqual(w.sent("ack"), [{ ack: true, seq: 1 }, { ack: true, seq: 2 }]);
  assert.deepEqual(w.sent("error"), [{ error: "boom" }]);
});

test("an async handler's failure and uncaught errors are reported", async () => {
  const w = worker();
  w.spicetify.on("menu", async () => { throw new Error("later"); });
  w.receive({ event: "menu", data: { id: "m" }, seq: 1 });
  await settle();
  let prevented = 0;
  w.emit("error", { message: "top level", preventDefault: () => prevented++ });
  w.emit("unhandledrejection", { reason: new Error("unhandled"), preventDefault: () => prevented++ });
  assert.deepEqual(w.sent("error").map((m) => m.error), ["later", "top level", "unhandled"]);
  assert.equal(prevented, 2, "so the host page doesn't report them again");
});

test("a handler added late still gets the current settings and state", async () => {
  const w = worker();
  w.receive({ event: "settings", data: { s: 1 }, seq: 1 });
  w.receive({ event: "button", data: "b", seq: 2 });
  const heard = [];
  w.spicetify.on("settings", (settings) => heard.push(settings));
  w.spicetify.on("button", (id) => heard.push(id));
  await settle();
  assert.deepEqual(JSON.parse(JSON.stringify(heard)), [{ s: 1 }]);
});

test("only the four events can be heard", () => {
  const w = worker();
  for (const name of ["toString", "ready", "constructor"]) {
    assert.throws(() => w.spicetify.on(name, () => {}), /event/);
  }
});

test("the prelude takes away nested workers, WebTransport and BroadcastChannel", () => {
  const w = worker('typeof Worker + typeof SharedWorker + typeof WebTransport + typeof BroadcastChannel', {
    Worker: function () {}, SharedWorker: function () {}, WebTransport: function () {},
    BroadcastChannel: function () {},
  });
  assert.equal(w.result, "undefined".repeat(4));
});

test("replies the prelude didn't ask for are ignored", () => {
  const w = worker();
  w.receive({ reply: 99, ok: 1 });
  assert.equal(w.posted.length, 1);
});

/** The host page with fake workers and a fake SpicetifyHost. */
function host() {
  const messages = [];
  const failures = [];
  const workers = [];
  let now = 0;
  class Worker {
    constructor(url) {
      if (url === "data:bad") throw new Error("blocked");
      this.url = url;
      this.delivered = [];
      this.terminated = false;
      workers.push(this);
    }
    postMessage(message) { this.delivered.push(message); }
    terminate() { this.terminated = true; }
  }
  const context = vm.createContext({
    Worker,
    performance: { now: () => now },
    SpicetifyHost: {
      message: (key, json) => messages.push([key, json]),
      failed: (key, reason) => failures.push([key, reason]),
    },
  });
  vm.runInContext(script("HOST"), context);
  return { context, messages, failures, workers, tick: (ms) => (now += ms), run: (code) => vm.runInContext(code, context) };
}

test("the host relays only strings of at most 1 MiB, under the key it started the worker with", () => {
  const h = host();
  h.run('start("one", "data:a")');
  const [one] = h.workers;
  one.onmessage({ data: "{}" });
  one.onmessage({ data: { call: 1 } });
  one.onmessage({ data: "x".repeat(MiB + 1) });
  one.onmessage({ data: "x".repeat(MiB) });
  assert.deepEqual(h.messages.map(([key, json]) => [key, json.length]), [["one", 2], ["one", MiB]]);
});

test("a worker sending over 1,000 messages a second is terminated", () => {
  const h = host();
  h.run('start("one", "data:a"); start("two", "data:b")');
  const [one, two] = h.workers;
  for (let i = 0; i < 1000; i++) one.onmessage({ data: "{}" });
  h.tick(1000);
  for (let i = 0; i < 1000; i++) one.onmessage({ data: "{}" });
  assert.equal(one.terminated, false);
  one.onmessage({ data: 5 });
  assert.equal(one.terminated, true);
  assert.deepEqual(h.failures, [["one", "Sent too many messages"]]);
  one.onmessage({ data: "{}" });
  assert.equal(h.messages.length, 2000, "nothing after it");
  assert.equal(two.terminated, false);
});

test("deliver reaches only a running worker, and stop terminates it", () => {
  const h = host();
  h.run('start("one", "data:a"); deliver("one", {event: "state"}); deliver("none", {})');
  const [one] = h.workers;
  h.run('stop("one"); deliver("one", {}); stop("one")');
  assert.equal(one.delivered.length, 1);
  assert.equal(one.terminated, true);
});

test("starting a key again replaces its worker, and a stale one is silent", () => {
  const h = host();
  h.run('start("one", "data:a"); start("one", "data:b")');
  const [old, current] = h.workers;
  old.onmessage({ data: "{}" });
  current.onmessage({ data: "{}" });
  assert.equal(old.terminated, true);
  assert.equal(h.messages.length, 1);
});

test("errors are cut short and count against the flood limit", () => {
  const h = host();
  h.run('start("one", "data:a")');
  const [one] = h.workers;
  const error = (message) => one.onerror({ message, preventDefault: () => {} });
  error("x".repeat(10_000));
  assert.equal(h.failures[0][1].length, 200);
  for (let i = 0; i < 999; i++) error("again");
  error("one too many");
  assert.equal(one.terminated, true);
  assert.equal(h.failures.at(-1)[1], "Sent too many messages");
});

test("errors reach Java, and the worker that can't be made fails", () => {
  const h = host();
  h.run('start("one", "data:a"); start("two", "data:bad")');
  let prevented = false;
  h.workers[0].onerror({ message: "SyntaxError", preventDefault: () => (prevented = true) });
  assert.deepEqual(h.failures, [["two", "Error: blocked"], ["one", "SyntaxError"]]);
  assert.ok(prevented);
});

/** The probe in a fake worker with the given globals. */
async function probe(globals) {
  const posted = [];
  const self = { postMessage: (message) => posted.push(JSON.parse(message)), ...globals };
  self.self = self;
  const context = vm.createContext(self, { codeGeneration: { strings: false } });
  vm.runInContext(script("PROBE"), context);
  await settle();
  await settle();
  return posted[0].probe;
}

const closedDb = { open: () => { throw new Error("SecurityError"); } };
const failing = () => Promise.reject(new Error("blocked"));
const blockedImport = () => { throw new Error("NetworkError"); };

test("the probe passes a sandbox where everything is closed", async () => {
  assert.deepEqual(await probe({ fetch: failing, indexedDB: closedDb, importScripts: blockedImport }), []);
});

test("the probe names everything that's open", async () => {
  const openDb = { open: () => { const request = {}; setImmediate(() => request.onsuccess()); return request; } };
  const found = [];
  const posted = [];
  const self = {
    postMessage: (message) => posted.push(JSON.parse(message)),
    fetch: () => Promise.resolve({}),
    indexedDB: openDb,
    importScripts: () => {},
    SpicetifyHost: {},
  };
  self.self = self;
  // One that can't be deleted, as on a platform where the prelude's removal wouldn't work.
  Object.defineProperty(self, "Worker", { value: function () {} });
  const context = vm.createContext(self);
  vm.runInContext(script("PROBE"), context);
  for (let i = 0; i < 5; i++) await settle();
  found.push(...posted[0].probe);
  assert.deepEqual(found, ["Worker", "eval", "Function", "importScripts", "fetch", "IndexedDB", "SpicetifyHost"]);
});

test("no IndexedDB at all is closed too", async () => {
  assert.deepEqual(await probe({ fetch: failing, importScripts: blockedImport }), []);
});
