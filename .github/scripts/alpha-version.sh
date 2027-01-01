#!/usr/bin/env bash
# alpha-version.sh <alpha> [tags-file]: prints `version=X.0.0-alphaNN` and `branch=integrate/X.0-alphaNN`.
# X.0.0 is the MAJOR after the newest stable tag vM.Y.Z (v3.0.0 -> 4.0.0-alpha01): this line breaks the old API. Prerelease tags never count. Tags come from
# `git tag` unless a file with one tag a line is given (the tests).
set -euo pipefail
alpha="${1:-}"
[[ "$alpha" =~ ^[0-9]{2}$ ]] || { echo "::error title=ALPHA_INVALID::alpha must be two digits (for example 01); got '${alpha}'"; exit 1; }
if [ -n "${2:-}" ]; then tags="$(cat "$2")"; else tags="$(git tag --list 'v*')"; fi
latest="$(grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' <<<"$tags" | sed 's/^v//' | sort -t. -k1,1n -k2,2n -k3,3n | tail -1 || true)"
[ -n "$latest" ] || { echo "::error title=NO_STABLE_TAG::no stable vX.Y.Z tag to derive the alpha from (is the checkout missing its tags?)"; exit 1; }
major="${latest%%.*}"
next="$((major + 1)).0"
echo "version=${next}.0-alpha${alpha}"
echo "branch=integrate/${next}-alpha${alpha}"
