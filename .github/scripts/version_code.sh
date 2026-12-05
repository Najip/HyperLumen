#!/usr/bin/env bash
# Print a monotonic, 32-bit-safe versionCode. The same rule as RKP-Mfr-Auto-Match and
# OhMyKeymint-webui-addon: time based and always increasing, at one-minute resolution:
#
#   1770000000 + floor(epoch_seconds / 60)
#
# Android compares versionCode as a 32-bit signed integer; INT32_MAX is not reached for ~700
# years. Every build is newer than the one before it, whatever its channel, so any build installs
# over any earlier one. Two builds produced inside the same minute share a code.
set -euo pipefail

epoch="${SOURCE_DATE_EPOCH:-$(date -u +%s)}"
echo $((1770000000 + epoch / 60))
