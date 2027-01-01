#!/usr/bin/env bash
# alpha-version.sh: X.0.0-alphaNN (next major) from the newest STABLE tag.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
script="$root/.github/scripts/alpha-version.sh"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
fail=0
check() { # name want-exit tags want-text
  printf '%s\n' $3 > "$work/tags"
  local out rc; out="$(bash "$script" "${5:-01}" "$work/tags" 2>&1)"; rc=$?
  if [ "$rc" = "$2" ] && grep -qF -- "$4" <<<"$out"; then echo "ok   $1"; else echo "FAIL $1 (exit $rc)"; echo "$out" | sed 's/^/    /'; fail=1; fi
}
check "3.0.0 -> 4.0.0-alpha01" 0 "v2.9.1 v3.0.0 v2.10.0" "version=4.0.0-alpha01"
check "the branch is named from it" 0 "v3.0.0" "branch=integrate/4.0-alpha01"
check "a later patch does not move the major" 0 "v3.0.0 v3.1.2" "version=4.0.0-alpha01"
check "numeric order, not text order (3 < 10)" 0 "v3.0.0 v10.0.0 v9.9.9" "version=11.0.0-alpha01"
check "an alpha tag is not a stable tag" 0 "v3.0.0 v4.0.0-alpha01" "version=4.0.0-alpha02" 02
check "no stable tag refuses" 1 "v4.0.0-alpha01" "NO_STABLE_TAG"
check "alpha must be two digits" 1 "v3.0.0" "ALPHA_INVALID" 1
[ $fail -eq 0 ] && echo "alpha-version: all passed"
exit $fail
