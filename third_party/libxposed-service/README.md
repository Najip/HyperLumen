# libxposed service

[libxposed/service](https://github.com/libxposed/service) (Apache License 2.0), used unmodified.
None of it is kept in this repository: its sources are fetched into `upstream/` for each build,
and `build.gradle.kts` here builds its interface (AIDL) and service (Java) parts as one library.

It works like a git submodule without being one: this repository uses SHA-256 object names and
libxposed/service SHA-1 ones, and git cannot link the two. `source` says where it comes from
and holds a pinned commit instead.

To build on your own machine, first: `python3 .github/scripts/third_party.py prepare`

## Which version a build uses

`track` holds one word.

- `fresh` (now): every build on GitHub takes the newest commit of libxposed/service. If the
  app does not build with it, the build is done again with the last version that did, and
  says so in its summary and in the release notes.
- `pinned`: every build uses exactly the commit written in `source`.
  For when a new version builds but breaks something on the phone: a build can't see that.

## Where the working versions are kept

Every version that a build succeeded with is saved, once, as a small archive on this
repository's **third-party** release (`libxposed-service-<date>-<commit>.tar.gz`). The fallback
takes the newest of them, so it works even when libxposed/service can't be reached or has
changed its history. If there is none yet, the fallback is the commit in `source`.

All of this is `.github/scripts/third_party.py`, called from the build workflow.
