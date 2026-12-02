# libxposed service (vendored)

Unmodified copy of [libxposed/service](https://github.com/libxposed/service) 102.0.1
(commit 0cfe0a4cd099f030f47251a6d5b35e259ec219c8), Apache License 2.0 (see LICENSE).

The interface AIDL files and the service Java sources are merged into one library module here.
It is vendored because the published AAR is built with a newer Android Gradle Plugin and
compileSdk than this project uses. Update by copying the same folders again.
