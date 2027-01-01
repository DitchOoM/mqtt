#!/usr/bin/env bash
# refuse-prerelease-deps.sh [catalog]: fails when a stable release would depend on a prerelease.
#
# A stable x.y.z must never make a user resolve an alpha, beta, rc or snapshot of a library: Maven Central has no notion of a
# prerelease, so the user's build would take it without asking. Only the entries of [libraries] count (plugins and tools are
# not in the POM); a version is a prerelease when it carries a qualifier after the number (`-alpha12`, `-SNAPSHOT`, `.RC1`).
# Used by release-flow.sh before a push to main may publish; alpha.yaml publishes prereleases on purpose and does not call it.
set -euo pipefail
catalog="${1:-$(cd "$(dirname "$0")/../.." && pwd)/gradle/libs.versions.toml}"
[ -f "$catalog" ] || { echo "::error title=CATALOG_MISSING::no version catalog at $catalog"; exit 1; }

found=$(awk '
  /^\[/ { section = $0; next }
  /^[ \t]*#/ || /^[ \t]*$/ { next }
  section == "[versions]" && match($0, /^[A-Za-z0-9_.-]+[ \t]*=[ \t]*"[^"]*"/) {
    key = $1; val = $0; sub(/^[^"]*"/, "", val); sub(/".*/, "", val); versions[key] = val; next
  }
  section == "[libraries]" {
    name = $1; v = ""
    if (match($0, /version\.ref[ \t]*=[ \t]*"[^"]*"/)) { r = substr($0, RSTART, RLENGTH); sub(/^[^"]*"/, "", r); sub(/"$/, "", r); v = "ref:" r }
    else if (match($0, /version[ \t]*=[ \t]*"[^"]*"/)) { r = substr($0, RSTART, RLENGTH); sub(/^[^"]*"/, "", r); sub(/"$/, "", r); v = "lit:" r }
    if (v != "") { n++; lib[n] = name; ver[n] = v }
  }
  END {
    for (i = 1; i <= n; i++) {
      v = ver[i]; kind = substr(v, 1, 3); v = substr(v, 5)
      if (kind == "ref") { ref = v; v = (ref in versions) ? versions[ref] : "" ; if (v == "") { print lib[i] " -> version.ref \"" ref "\" is not in [versions]"; continue } }
      if (tolower(v) ~ /(-|\.)(alpha|beta|rc|snapshot|dev|eap|m[0-9]+|milestone|preview)/ || v ~ /-/) print lib[i] " = " v
    }
  }' "$catalog")
if [ -n "$found" ]; then
  echo "$found" | head -40
  echo "::error title=PRERELEASE_DEPENDENCY::a stable release would depend on a prerelease (see above); publish this one with alpha.yaml, or wait for the stable version of each"
  exit 1
fi
echo "no library of $(basename "$catalog") is a prerelease"
