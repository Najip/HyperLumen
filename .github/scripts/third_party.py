#!/usr/bin/env python3
"""Third-party source: a git submodule, and which commit of it a build uses.

One library so far: libxposed service, the submodule third_party/libxposed-service/upstream.
The commit the submodule points at is the pinned one. "track", next to the library's build
file, holds one word: fresh or pinned.

  prepare    get the source: the newest upstream commit (fresh) or the pinned one. If upstream
             can't be reached, the newest saved working version.
  fallback   the build failed: switch to the last working version, if that is another one
             (exit 0 = switched, build again; exit 1 = nothing else to try).
  snapshot   after a build that worked: pack the source it used, to be saved on the
             "third-party" release (the workflow uploads it when that version isn't there yet).

Working versions are kept as release assets and not as commits: upstream's history has
workflow files in it, which a workflow's own token may not push, and nothing has to be
committed in anyone's name this way. Moving the pin itself is a commit made on purpose.

Needs git and python3 only. GH_TOKEN / GITHUB_REPOSITORY are used to read the saved versions.
On your own machine "git submodule update --init" is all a build needs (the pinned commit).
"""
import json
import os
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
LIB = os.path.join(ROOT, "third_party", "libxposed-service")
UP = os.path.join(LIB, "upstream")
NAME = "libxposed-service"
RELEASE = "third-party"
# What the build uses of it (the rest of upstream's repository is its own build setup).
PARTS = ["interface/src/main/aidl", "service/src/main/java", "service/src/main/AndroidManifest.xml", "LICENSE"]
STATE = os.path.join(os.environ.get("RUNNER_TEMP", "/tmp"), "third_party.json")


def say(text):
    print("third-party: " + text, flush=True)


def git(*args, cwd=UP, check=True):
    r = subprocess.run(["git", *args], cwd=cwd, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if check and r.returncode != 0:
        raise RuntimeError("git " + " ".join(args) + ": " + r.stderr.strip())
    return r.stdout.strip()


def settings():
    path = os.path.relpath(UP, ROOT)
    out = {"repo": git("config", "-f", ".gitmodules", "submodule." + path + ".url", cwd=ROOT),
           # The commit the submodule points at in the commit being built.
           "commit": git("ls-tree", "HEAD", path, cwd=ROOT).split()[2]}
    with open(os.path.join(LIB, "track")) as f:
        out["track"] = f.read().strip() or "fresh"
    return out


def complete():
    return all(os.path.exists(os.path.join(UP, p)) for p in PARTS)


def current():
    """The commit in upstream/ right now (the submodule, or an unpacked saved version)."""
    if os.path.exists(os.path.join(UP, ".git")):
        return git("rev-parse", "HEAD")
    try:
        with open(os.path.join(UP, "SOURCE")) as f:
            for line in f:
                if line.startswith("commit="):
                    return line.split("=", 1)[1].strip()
    except OSError:
        pass
    return ""


def checkout(commit):
    """upstream/ = the submodule at commit ("" = upstream's newest). Returns the commit."""
    path = os.path.relpath(UP, ROOT)
    if not os.path.exists(os.path.join(UP, ".git")):
        shutil.rmtree(UP, ignore_errors=True)       # (what a fallback may have unpacked there)
        os.makedirs(UP)
    git("submodule", "update", "--init", "--force", "--", path, cwd=ROOT)
    if not commit:
        commit = git("ls-remote", "origin", "HEAD").split()[0]
    if git("rev-parse", "HEAD") != commit:
        git("fetch", "-q", "origin", commit)
        git("checkout", "-q", "--detach", "FETCH_HEAD")
    if not complete():
        raise RuntimeError("upstream at " + commit[:7] + " no longer has " + ", ".join(PARTS))
    return git("rev-parse", "HEAD")


def api(path, raw=False):
    repo, token = os.environ.get("GITHUB_REPOSITORY"), os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if not repo or not token:
        raise RuntimeError("no GITHUB_REPOSITORY / GH_TOKEN")
    req = urllib.request.Request("https://api.github.com/repos/" + repo + path, headers={
        "Authorization": "Bearer " + token,
        "Accept": "application/octet-stream" if raw else "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28"})
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read() if raw else json.load(r)


def saved():
    """The saved working versions, newest first: [(commit7, asset id, name)]."""
    try:
        rel = api("/releases/tags/" + RELEASE)
    except Exception as e:                      # no such release yet, or no network
        say("no saved versions to read (" + str(e) + ")")
        return []
    found = [a for a in rel.get("assets", []) if a["name"].startswith(NAME + "-") and a["name"].endswith(".tar.gz")]
    found.sort(key=lambda a: a.get("created_at", ""), reverse=True)
    return [(a["name"][:-len(".tar.gz")].rsplit("-", 1)[-1], a["id"], a["name"]) for a in found]


def restore(asset_id, name):
    data = api("/releases/assets/%d" % asset_id, raw=True)
    tmp = os.path.join(os.environ.get("RUNNER_TEMP", "/tmp"), name)
    with open(tmp, "wb") as f:
        f.write(data)
    shutil.rmtree(UP, ignore_errors=True)
    os.makedirs(UP)
    with tarfile.open(tmp) as t:
        for m in t.getmembers():                # our own archives: plain files under known folders
            if m.name.startswith("/") or ".." in m.name.split("/") or not (m.isfile() or m.isdir()):
                raise RuntimeError("unexpected entry in " + name + ": " + m.name)
        t.extractall(UP)
    if not complete():
        raise RuntimeError(name + " is incomplete")
    return current()


def remember(**kw):
    state = {}
    try:
        with open(STATE) as f:
            state = json.load(f)
    except (OSError, ValueError):
        pass
    state.update(kw)
    with open(STATE, "w") as f:
        json.dump(state, f)
    out = os.environ.get("GITHUB_OUTPUT")
    if out:
        with open(out, "a") as f:
            for k, v in kw.items():
                f.write("tp_%s=%s\n" % (k, v))
    return state


def prepare():
    s = settings()
    fresh = s["track"] != "pinned"
    try:
        commit = checkout("" if fresh else s["commit"])
        say("%s %s, %s" % (NAME, commit[:7], "the newest upstream commit" if fresh else "the pinned commit"))
        remember(commit=commit, note="%s %s (%s)" % (NAME, commit[:7], "newest upstream" if fresh else "pinned"), fell_back="")
    except Exception as e:
        say("upstream can't be used (" + str(e) + "): taking the newest saved working version")
        versions = saved()
        if not versions:
            raise SystemExit("third-party: " + NAME + " is not available from upstream, and no working version has been saved yet")
        commit = restore(versions[0][1], versions[0][2])
        remember(commit=commit, note="%s %s (saved working version: upstream could not be reached)" % (NAME, commit[:7]), fell_back="upstream")


def fallback():
    s = settings()
    have = current()
    for short, asset_id, name in saved():
        if have.startswith(short):
            continue
        try:
            commit = restore(asset_id, name)
        except Exception as e:
            say("could not use " + name + " (" + str(e) + ")")
            continue
        say("build failed with %s: trying again with the last working version, %s" % (have[:7], commit[:7]))
        remember(commit=commit, note="%s %s (last working version: %s did not build)" % (NAME, commit[:7], have[:7]), fell_back=have[:7])
        return 0
    if have != s["commit"]:
        try:
            commit = checkout(s["commit"])
            say("build failed with %s: trying again with the pinned commit, %s" % (have[:7], commit[:7]))
            remember(commit=commit, note="%s %s (pinned: %s did not build)" % (NAME, commit[:7], have[:7]), fell_back=have[:7])
            return 0
        except Exception as e:
            say("the pinned commit can't be fetched (" + str(e) + ")")
    say("no other version of " + NAME + " to fall back to: the failure is not about it")
    return 1


def snapshot(out_dir):
    commit = current()
    if not commit or not complete():
        raise SystemExit("third-party: nothing to pack")
    os.makedirs(out_dir, exist_ok=True)
    name = "%s-%s-%s.tar.gz" % (NAME, time.strftime("%Y%m%d", time.gmtime()), commit[:7])
    src = os.path.join(out_dir, "SOURCE")
    with open(src, "w") as f:
        f.write("repo=%s\ncommit=%s\n" % (settings()["repo"], commit))
    with tarfile.open(os.path.join(out_dir, name), "w:gz") as t:
        for p in PARTS:
            t.add(os.path.join(UP, p), arcname=p)
        t.add(src, arcname="SOURCE")
    os.remove(src)
    note = remember().get("note") or "%s %s" % (NAME, commit[:7])
    remember(asset=name, short=commit[:7], note=note)       # (the note again: a fallback may have changed it)
    say("packed " + name)


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else ""
    if what == "prepare":
        prepare()
    elif what == "fallback":
        sys.exit(fallback())
    elif what == "snapshot":
        snapshot(sys.argv[2])
    else:
        raise SystemExit(__doc__)
