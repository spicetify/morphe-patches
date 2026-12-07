#!/usr/bin/env python3
"""Checks registry/extensions.json, and the repository, manifest and script behind its entries.

    check-registry.py registry/extensions.json [--base OLD.json]

With --base (a pull request), only entries OLD.json lacks are fetched. Without it (the daily run),
all are. The rules are the ones in docs/extensions.md. Everything read is untrusted: none of it
runs, URLs are built only from checked values, redirects are refused, and free text is printed
with ascii() and "#" escaped, so it can't hide behind control characters or forge a workflow
command: Actions reads "::" at the start of a line, and "##[" anywhere in one.
"""

import argparse
import http.client
import json
import os
import re
import sys
import urllib.error
import urllib.request

KIB = 1024
PERMISSIONS = ("player.read", "player.control", "library.read")
# Local names, then Spotify's own domains and the links its app opens. Each also covers its subdomains.
BANNED_HOSTS = ("localhost", "local", "internal", "lan", "home.arpa",
                "spotify.com", "spotify.net", "spoti.fi", "spotify.link", "spotify.app.link",
                "spotify-alternate.app.link", "spotify.test-app.link", "spotify-alternate.test-app.link",
                "scdn.co", "spotifycdn.com")
# Two labels or more. The last one starts with a letter, as every TLD does and no form of IP address does.
HOST = re.compile(r"(\*\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?")


class Invalid(Exception):
    pass


def need(condition, message):
    if not condition:
        raise Invalid(message)


def safe(value):
    """An untrusted value, as the log may show it."""
    return ascii(value).replace("#", "\\x23")


def parse(data, **options):
    """JSON from untrusted bytes. A BOM is fine; deep nesting and huge numbers are not."""
    try:
        return json.loads(data.decode("utf-8-sig"), **options)
    except (ValueError, RecursionError) as error:
        raise Invalid(f"not valid UTF-8 JSON: {error}") from None


def is_path(value):
    """The rule for script, branch and dir."""
    return (isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9._/-]+", value) is not None
            and ".." not in value and not value.startswith("/"))


def unique_keys(pairs):
    # The last of two equal keys wins, which a reviewer reading the first one would miss.
    need(len(dict(pairs)) == len(pairs), "a key appears twice")
    return dict(pairs)


def check_registry(data):
    """The registry's entries."""
    need(len(data) <= 256 * KIB, "over 256 KiB")
    registry = parse(data, object_pairs_hook=unique_keys)
    need(isinstance(registry, dict) and type(registry.get("version")) is int and registry["version"] == 1,
         'needs "version": 1')
    entries = registry.get("extensions")
    need(isinstance(entries, list) and len(entries) <= 500, '"extensions" must be a list of at most 500')
    ids = set()
    for number, entry in enumerate(entries, 1):
        where = f"entry {number}: "
        need(isinstance(entry, dict), where + "not an object")
        name, repo = entry.get("id"), entry.get("repo")
        need(isinstance(name, str) and re.fullmatch(r"[a-z0-9-]{3,40}", name) and name != "test",
             where + '"id" must match [a-z0-9-]{3,40} and not be "test"')
        need(name not in ids, where + f'the id "{name}" is used twice')
        ids.add(name)
        need(isinstance(repo, str) and re.fullmatch(r"[A-Za-z0-9._-]+/[A-Za-z0-9._-]+", repo)
             and not {".", ".."} & set(repo.split("/")), where + '"repo" must be owner/name')
        need(type(entry.get("repoId")) is int and entry["repoId"] > 0, where + "\"repoId\" must be GitHub's number")
        need(is_path(entry.get("branch")), where + '"branch" breaks the path rule')
        need("dir" not in entry or is_path(entry["dir"]), where + '"dir" breaks the path rule')
    return entries


def length(value):
    return len(value.encode("utf-16-le", "surrogatepass")) // 2  # Java's String.length(), which the app counts


def text(value, limit, what):
    need(isinstance(value, str) and value.strip(), f"{what} is missing")
    need(length(value) <= limit, f"{what} is over {limit} characters")


def items(manifest, key, limit=None):
    """An optional list. JSON null counts as absent."""
    value = manifest.get(key)
    if value is None:
        return []
    need(isinstance(value, list), f'"{key}" must be a list')
    need(limit is None or len(value) <= limit, f'"{key}" has over {limit} items')
    return value


def is_id(value):
    return isinstance(value, str) and re.fullmatch(r"[a-z0-9_]{1,32}", value) is not None


def is_host(host):
    if not isinstance(host, str) or len(host) > 253 or not HOST.fullmatch(host):
        return False
    name = host.removeprefix("*.")
    return not any(name == banned or name.endswith("." + banned) for banned in BANNED_HOSTS)


def check_manifest(data):
    need(len(data) <= 16 * KIB, "the manifest is over 16 KiB")
    manifest = parse(data)
    need(isinstance(manifest, dict), "the manifest is not an object")
    need(type(manifest.get("api")) is int and manifest["api"] >= 1, '"api" must be 1')
    need(manifest["api"] == 1, 'needs a newer Spicetify: "api" is higher than 1')
    for key, limit in (("name", 50), ("description", 300), ("version", 20)):
        text(manifest.get(key), limit, f'"{key}"')
    need(is_path(manifest.get("script")), '"script" breaks the path rule')
    for permission in items(manifest, "permissions"):
        need(permission in PERMISSIONS, f"needs a newer Spicetify: unknown permission {safe(permission)}")
    for host in items(manifest, "hosts", 8):
        need(is_host(host), f"host {safe(host)} is not allowed")
    for menu in items(manifest, "menus", 4):
        need(isinstance(menu, dict) and is_id(menu.get("id")), 'a menu needs an "id" of [a-z0-9_]{1,32}')
        on = menu.get("on")
        need(isinstance(on, list) and on and all(kind in ("track", "artist", "playlist") for kind in on),
             'a menu\'s "on" must list track, artist or playlist')
        text(menu.get("title"), 40, 'a menu\'s "title"')
    for setting in items(manifest, "settings", 20):
        need(isinstance(setting, dict) and is_id(setting.get("id")), 'a setting needs an "id" of [a-z0-9_]{1,32}')
        kind, description, default = setting.get("type"), setting.get("description"), setting.get("default")
        need(kind in ("toggle", "text", "button"), 'a setting\'s "type" must be toggle, text or button')
        text(setting.get("title"), 60, 'a setting\'s "title"')
        need(description is None or isinstance(description, str) and length(description) <= 200,
             'a setting\'s "description" must be text of at most 200 characters')
        if default is not None and kind == "toggle":
            need(isinstance(default, bool), 'a toggle setting\'s "default" must be true or false')
        if default is not None and kind == "text":
            need(isinstance(default, str) and length(default) <= 2000,
                 'a text setting\'s "default" must be text of at most 2000 characters')
    return manifest


class NoRedirects(urllib.request.HTTPRedirectHandler):
    # GitHub redirects a renamed or transferred repository, whose old name anyone can then take.
    def redirect_request(self, *args):
        return None


OPENER = urllib.request.build_opener(NoRedirects)


def fetch(url, limit, token=None):
    """At most limit + 1 bytes of url, so the caller can tell that it's over."""
    headers = {"User-Agent": "spicetify-registry-check"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    try:
        with OPENER.open(urllib.request.Request(url, headers=headers), timeout=15) as response:
            return response.read(limit + 1)
    except urllib.error.HTTPError as error:
        error.close()
        reason = {301: "moved (renamed or transferred)", 404: "not found"}.get(error.code, f"HTTP {error.code}")
        raise Invalid(f"{url}: {reason}") from None
    except (OSError, http.client.HTTPException) as error:
        raise Invalid(f"{url}: {safe(error)}") from None


def check_listing(entry, fetch, token):
    """Checks an entry against GitHub, and returns what its reviewer should see."""
    repo, branch = entry["repo"], entry["branch"]
    number = parse(fetch(f"https://api.github.com/repos/{repo}", 256 * KIB, token)).get("id")
    need(number == entry["repoId"], f"repoId is {entry['repoId']}, but GitHub's number for {repo} is {number}")
    folder = f"{entry['dir']}/" if "dir" in entry else ""
    raw = f"https://raw.githubusercontent.com/{repo}/refs/heads/{branch}/{folder}"
    manifest = check_manifest(fetch(raw + "spicetify-android.json", 16 * KIB))
    script = fetch(raw + manifest["script"], 512 * KIB)
    need(len(script) <= 512 * KIB, "the script is over 512 KiB")
    try:
        script.decode("utf-8")
    except UnicodeDecodeError:
        raise Invalid("the script is not UTF-8") from None
    titles = [item["title"] for key in ("menus", "settings") for item in manifest.get(key) or []]
    return "\n".join((
        f"  name: {safe(manifest['name'])}, version {safe(manifest['version'])}",
        f"  description: {safe(manifest['description'])}",
        f"  permissions: {', '.join(manifest.get('permissions') or []) or 'none'}",
        f"  hosts: {', '.join(manifest.get('hosts') or []) or 'none'}",
        f"  menu and setting titles: {safe(titles)}",
        f"  script: https://github.com/{repo}/blob/refs/heads/{branch}/{folder}{manifest['script']} ({len(script)} bytes)"))


def read(path):
    with open(path, "rb") as file:
        return file.read(256 * KIB + 1)


def main(argv=None, fetch=fetch):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("registry")
    parser.add_argument("--base", help="the registry before the change; entries it has are not fetched")
    args = parser.parse_args(argv)
    try:
        entries = check_registry(read(args.registry))
    except (OSError, Invalid) as problem:
        print(f"{args.registry}: {problem}")
        return 1
    old = []
    if args.base:
        try:
            old = check_registry(read(args.base))
        except (OSError, Invalid) as problem:
            print(f"{args.base}: {problem}, so every entry is checked")
    listed = {entry["id"] for entry in old}
    changed = [entry for entry in entries if entry not in old]
    failed = 0
    for entry in changed:
        name = entry["id"] + (" (changes a listed extension)" if entry["id"] in listed else "")
        try:
            summary = check_listing(entry, fetch, os.environ.get("GITHUB_TOKEN"))
            print(f"{name}: ok\n{summary}")
        except Invalid as problem:
            failed += 1
            print(f"{name}: {problem}")
    print(f"{len(entries)} entries, {len(changed)} checked, {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
