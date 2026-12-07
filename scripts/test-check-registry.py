import contextlib
import http.server
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("check_registry", Path(__file__).with_name("check-registry.py"))
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)

ENTRY = {"id": "skip-short", "repo": "someone/skip-short", "repoId": 123456789, "branch": "main"}
TOOL = {"id": "weighted", "repo": "someone/tools", "repoId": 234567890, "branch": "main", "dir": "android/weighted"}
MANIFEST = {
    "api": 1,
    "name": "Skip short songs",
    "description": "Skips songs shorter than you choose.",
    "version": "1.0.0",
    "script": "main.js",
    "permissions": ["player.read", "player.control"],
    "hosts": [],
    "menus": [{"id": "keep", "on": ["track"], "title": "Never skip this song"}],
    "settings": [{"id": "shortest", "type": "text", "title": "Shortest song (seconds)", "default": "60"}],
}
API = "https://api.github.com/repos/someone/skip-short"
RAW = "https://raw.githubusercontent.com/someone/skip-short/refs/heads/main/"


def registry(*entries, **extra):
    return json.dumps({"version": 1, "extensions": list(entries), **extra}).encode()


def manifest(**changes):
    return json.dumps({**MANIFEST, **changes}).encode()


class RegistryTest(unittest.TestCase):
    def refused(self, data):
        with self.subTest(data=data[:90]), self.assertRaises(check.Invalid):
            check.check_registry(data)

    def test_good_files_pass(self):
        self.assertEqual(len(check.check_registry(b"\xef\xbb\xbf" + registry(ENTRY, TOOL))), 2)
        check.check_registry(registry(*[{**ENTRY, "id": f"x-{number}"} for number in range(500)]))
        check.check_registry(Path(__file__).parents[1].joinpath("registry/extensions.json").read_bytes())

    def test_bad_entries_are_refused(self):
        bad = {"id": ["Abc", "ab", "a" * 41, "test", "a_b", "abc\n", 5, None],
               "repo": ["owner", "a/b/c", "../b", "a/..", "a/.", "a/b?c", "a /b", None],
               "repoId": [0, -1, "1", 1.5, True, None],
               "branch": ["", "/main", "a..b", "a b", "a?b", "main\n", None],
               "dir": ["", "/x", "x/..", "x#y", "x%2e", None]}
        for key, values in bad.items():
            for value in values:
                self.refused(registry({**ENTRY, key: value}))

    def test_bad_files_are_refused(self):
        for data in (b"", b"\xff", b"[]", b'{"version": 2, "extensions": []}',
                     b'{"version": true, "extensions": []}', b'{"version": 1}',
                     b'{"version": 1, "extensions": [], "extensions": []}', registry("x"),
                     registry(ENTRY, {**TOOL, "id": ENTRY["id"]}),
                     registry(*[{**ENTRY, "id": f"x-{number}"} for number in range(501)]),
                     registry(padding="x" * 256 * 1024), b"[" * 100_000):
            self.refused(data)


class ManifestTest(unittest.TestCase):
    def refused(self, message, **changes):
        with self.subTest(changes=repr(changes)[:90]), self.assertRaisesRegex(check.Invalid, message):
            check.check_manifest(manifest(**changes))

    def test_the_example_passes_with_a_bom_nulls_and_unknown_keys(self):
        check.check_manifest(manifest())
        check.check_manifest(b"\xef\xbb\xbf" + manifest(
            later={"key": 1}, permissions=None, hosts=None, menus=None, settings=None))

    def test_fields(self):
        check.check_manifest(manifest(name="n" * 50, description="d" * 300, version="v" * 20))
        self.refused("name", name="n" * 51)
        self.refused("name", name="\U0001F600" * 26)  # 52 characters as the app counts them
        self.refused("name", name=" ")
        self.refused("name", name=None)
        self.refused("description", description="d" * 301)
        self.refused("version", version="v" * 21)
        self.refused("version", version=1)
        self.refused("16 KiB", later="x" * 16 * 1024)
        self.refused("newer Spicetify", api=2)
        self.refused("api", api="1")
        self.refused("api", api=True)
        self.refused("api", api=None)
        self.refused("newer Spicetify", permissions=["player.read", "player.volume"])
        self.refused("permissions", permissions="player.read")
        for script in ("../main.js", "/main.js", "a b.js", "main.js?x", "", 5, None):
            self.refused("script", script=script)
        with self.assertRaises(check.Invalid):
            check.check_manifest(b"[" * 10_000)

    def test_hosts(self):
        check.check_manifest(manifest(hosts=["example.com", "*.example.org", "api.example.co.uk",
                                             "xn--bcher-kva.example", "notspotify.com", "a.myscdn.co"]))
        for host in ("example", "*.com", "*example.com", "a.*.example.com", "Example.com", "example.com.",
                     "example.com:443", "https://example.com", "example.com/x", "a_b.example.com", "-a.example.com",
                     "1.2.3.4", "127.1", "0x7f.0x1", "[::1]", "example.com\n", 5,
                     "localhost", "a.localhost", "printer.local", "*.printer.local", "x.internal", "router.lan",
                     "home.arpa", "a.home.arpa", "spotify.com", "api.spotify.com", "*.spotify.com", "x.spotify.net",
                     "spoti.fi", "spotify.link", "a.spotify.app.link", "spotify-alternate.app.link", "spotify.test-app.link",
                     "a.spotify-alternate.test-app.link", "i.scdn.co", "a.spotifycdn.com"):
            self.refused("host", hosts=[host])
        self.refused("hosts", hosts=[f"h{number}.example.com" for number in range(9)])

    def test_menus_and_settings(self):
        menu = {"id": "keep", "on": ["track", "artist", "playlist"], "title": "t" * 40}
        toggle = {"id": "a_1", "type": "toggle", "title": "t" * 60, "description": "d" * 200, "default": True}
        text = {"id": "text", "type": "text", "title": "Text", "default": "x" * 2000}
        button = {"id": "go", "type": "button", "title": "Go"}
        check.check_manifest(manifest(menus=[menu] * 4, settings=[toggle, text, button] + [button] * 17))
        for change in ({"id": "Keep"}, {"id": "k" * 33}, {"on": []}, {"on": "track"}, {"on": ["album"]},
                       {"title": "t" * 41}, {"title": ""}):
            self.refused("menu", menus=[{**menu, **change}])
        for change in ({"id": "a-b"}, {"type": "slider"}, {"title": "t" * 61}, {"title": None},
                       {"description": "d" * 201}, {"default": "true"}, {"type": "text", "default": "x" * 2001},
                       {"type": "text", "default": 60}):
            self.refused("setting", settings=[{**toggle, **change}])
        self.refused("menus", menus=[menu] * 5)
        self.refused("settings", settings=[button] * 21)
        self.refused("menu", menus=["keep"])


class ListingTest(unittest.TestCase):
    def setUp(self):
        self.files = {API: b'{"id": 123456789}', RAW + "spicetify-android.json": manifest(),
                      RAW + "main.js": b"spicetify.on('state', () => {});"}
        self.fetched = []

    def fetch(self, url, limit, token=None):
        self.fetched.append((url, token))
        if url not in self.files:
            raise check.Invalid(f"{url}: not found")
        return self.files[url][:limit + 1]

    def run_main(self, *entries, base=None):
        with tempfile.TemporaryDirectory() as folder:
            Path(folder, "new.json").write_bytes(registry(*entries))
            arguments = [str(Path(folder, "new.json"))]
            if base is not None:
                Path(folder, "base.json").write_bytes(registry(*base))
                arguments += ["--base", str(Path(folder, "base.json"))]
            with contextlib.redirect_stdout(io.StringIO()) as output:
                status = check.main(arguments, fetch=self.fetch)
        return status, output.getvalue()

    def test_a_good_entry_passes_and_only_the_api_gets_the_token(self):
        with patch.dict(os.environ, GITHUB_TOKEN="read-only"):
            status, output = self.run_main(ENTRY)
        self.assertEqual(status, 0, output)
        self.assertEqual(self.fetched, [(API, "read-only"), (RAW + "spicetify-android.json", None),
                                        (RAW + "main.js", None)])
        self.assertIn("permissions: player.read, player.control", output)
        self.assertIn("https://github.com/someone/skip-short/blob/refs/heads/main/main.js", output)

    def test_a_folder_holds_the_manifest_and_its_script(self):
        raw = "https://raw.githubusercontent.com/someone/tools/refs/heads/main/android/weighted/"
        self.files = {"https://api.github.com/repos/someone/tools": b'{"id": 234567890}',
                      raw + "spicetify-android.json": manifest(script="src/main.js"), raw + "src/main.js": b""}
        status, output = self.run_main(TOOL)
        self.assertEqual(status, 0, output)

    def test_failures(self):
        for url, content, message in ((API, b'{"id": 1}', "GitHub's number for someone/skip-short is 1"),
                                      (API, None, "not found"),
                                      (RAW + "spicetify-android.json", None, "not found"),
                                      (RAW + "spicetify-android.json", manifest(api=2), "newer Spicetify"),
                                      (RAW + "main.js", None, "not found"),
                                      (RAW + "main.js", b"x" * (512 * 1024 + 1), "over 512 KiB"),
                                      (RAW + "main.js", b"\xff", "not UTF-8")):
            with self.subTest(message=message):
                self.setUp()
                self.files[url] = content
                if content is None:
                    del self.files[url]
                status, output = self.run_main(ENTRY)
                self.assertEqual(status, 1)
                self.assertIn(message, output)

    def test_only_new_and_changed_entries_are_fetched(self):
        self.assertEqual(self.run_main(ENTRY, base=[ENTRY, TOOL])[0], 0)  # unchanged, and one removed
        self.assertEqual(self.fetched, [])
        status, output = self.run_main({**ENTRY, "repoId": 1}, base=[ENTRY])
        self.assertEqual(status, 1)
        self.assertIn("changes a listed extension", output)

    def test_untrusted_text_cannot_start_a_line_or_a_command(self):
        hostile = "x\n::a::y##[b]"  # Actions also reads "##[" anywhere in a line
        self.files[RAW + "spicetify-android.json"] = manifest(
            name=hostile, description=hostile, version=hostile,
            menus=[{"id": "a", "on": ["track"], "title": hostile}])
        status, output = self.run_main(ENTRY)
        self.assertEqual(status, 0, output)
        self.files[RAW + "spicetify-android.json"] = manifest(permissions=[hostile])
        output += self.run_main(ENTRY)[1]
        self.files[RAW + "spicetify-android.json"] = manifest(hosts=[hostile])
        output += self.run_main(ENTRY)[1]
        output += self.run_main({**ENTRY, "id": hostile})[1]
        self.assertFalse([line for line in output.splitlines() if line.startswith("::")], output)
        self.assertNotIn("##[", output)

    def test_a_missing_registry_fails_and_a_missing_base_checks_everything(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()):
            missing = str(Path(folder, "missing.json"))
            self.assertEqual(check.main([missing]), 1)
            Path(folder, "new.json").write_bytes(registry(ENTRY))
            self.assertEqual(check.main([str(Path(folder, "new.json")), "--base", missing], fetch=self.fetch), 0)
        self.assertEqual(len(self.fetched), 3)


class FetchTest(unittest.TestCase):
    def test_redirects_are_refused_and_answers_cut_off(self):
        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path == "/moved":
                    self.send_response(301)
                    self.send_header("Location", "/file")
                    self.end_headers()
                else:
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(b"x" * 100)

            def log_message(self, *arguments):
                pass

        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            url = f"http://127.0.0.1:{server.server_port}"
            self.assertEqual(check.fetch(url + "/file", 10), b"x" * 11)
            with self.assertRaisesRegex(check.Invalid, "moved"):
                check.fetch(url + "/moved", 10)
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
