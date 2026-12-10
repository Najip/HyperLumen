# libxposed service

[libxposed/service](https://github.com/libxposed/service) (Apache License 2.0), used unmodified.
None of it is copied into this repository: `upstream/` is a git submodule, and
`build.gradle.kts` here builds its interface (AIDL) and service (Java) parts as one library.

To build on your own machine, first: `git submodule update --init`

## Which version a build uses

`track` holds one word.

- `fresh` (now): every build on GitHub takes the newest commit of libxposed/service. If the
  app does not build with it, the build is done again with the last version that did, and
  says so in its summary and in the release notes.
- `pinned`: every build uses exactly the commit the submodule points at in this repository.
  For when a new version builds but breaks something on the phone: a build can't see that.

## Where the working versions are kept

Every version that a build succeeded with is saved, once, as a small archive on this
repository's **third-party** release (`libxposed-service-<date>-<commit>.tar.gz`). The fallback
takes the newest of them, so it works even when libxposed/service can't be reached or has
changed its history. If there is none yet, the fallback is the commit the submodule points at.

All of this is `.github/scripts/third_party.py`, called from the build workflow.
