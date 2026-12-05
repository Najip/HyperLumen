#!/usr/bin/env bash
# Prints the base version (vX.Y.Z) the next build belongs to: one patch above the newest full release, or what
# app/build.gradle.kts asks for when that is higher (the way to start a new minor or major line: set baseVersion
# there once). The same rule as RKP-Mfr-Auto-Match and OhMyKeymint-webui-addon.
#
# "Newest full release" is the highest plain vX.Y.Z tag (a full release made by the workflow). Pre-release
# (vX.Y.Z-pre.N) and canary (vX.Y.Z-canary-<commit>-b<run>) tags don't count.
#
# So after v0.2.0 is released, the next canary is v0.2.1-canary-<commit>, the next pre-release v0.2.1-pre.1 and the
# next release v0.2.1, without anyone editing the version by hand.
#
# Needs the tags (actions/checkout with fetch-depth: 0). Used by build.yml.
set -euo pipefail
cd "$(dirname "$0")/../.."

# "v0.4.2-hotfix.2" -> "0.4.2"; prints nothing when the text is not a version
triple() {
  local v="${1#v}"
  v="${v%%-*}"
  if [[ "$v" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then echo "$v"; fi
}

released="$(
  { git tag -l 'v[0-9]*' 2>/dev/null | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sed 's/^v//' || true; } | sort -V | tail -n 1
)"
wanted="$(triple "$(sed -n 's/^val baseVersion = "\(.*\)".*/\1/p' app/build.gradle.kts | head -n 1 | tr -d '\r')")"
wanted="${wanted:-0.1.0}"

if [[ -n "$released" ]]; then
  IFS='.' read -r major minor patch <<< "$released"
  next="${major}.${minor}.$((patch + 1))"
else
  next="$wanted"
fi
echo "v$(printf '%s\n%s\n' "$wanted" "$next" | sort -V | tail -n 1)"
