#!/usr/bin/env bash
# Prints the newest commit of this branch that changed no workflow file. A workflow's own token may
# not create a tag on a commit that changes one (GitHub answers 403), so release tags that only
# need "somewhere to sit" go here. Needs the history (actions/checkout with fetch-depth: 0).
set -euo pipefail
cd "$(dirname "$0")/../.."
for c in $(git rev-list -n 200 HEAD); do
  if ! git diff-tree --no-commit-id --name-only -r "$c" | grep -q '^\.github/workflows/'; then
    echo "$c"
    exit 0
  fi
done
git rev-parse HEAD
