#!/usr/bin/env bash
# refuse-prerelease-deps.sh: a stable release may not depend on a prerelease library. Plugins and tools do not count.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
script="$root/.github/scripts/refuse-prerelease-deps.sh"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
fail=0
check() { # name want-exit catalog-file [text that must be in the output]
  local out rc; out="$(bash "$script" "$3" 2>&1)"; rc=$?
  if [ "$rc" = "$2" ] && { [ -z "${4:-}" ] || grep -qF -- "$4" <<<"$out"; }; then echo "ok   $1"; else echo "FAIL $1 (exit $rc)"; echo "$out" | sed 's/^/    /'; fail=1; fi
}
cat > "$work/stable.toml" <<'T'
[versions]
kotlin = "2.3.0"
buffer = "7.0.0"
detekt = "2.0.0-alpha.6"
[libraries]
buffer = { module = "com.ditchoom:buffer", version.ref = "buffer" }
okio = { module = "com.squareup.okio:okio", version = "3.9.0" }
[plugins]
detekt = { id = "dev.detekt", version.ref = "detekt" }
T
check "stable libraries pass, a prerelease plugin does not count" 0 "$work/stable.toml" "no library"
sed 's/^buffer = "7.0.0"/buffer = "7.0.0-alpha12"/' "$work/stable.toml" > "$work/alpha.toml"
check "an alpha through version.ref is refused and named" 1 "$work/alpha.toml" "buffer = 7.0.0-alpha12"
sed 's/"3.9.0"/"3.10.0-SNAPSHOT"/' "$work/stable.toml" > "$work/snap.toml"
check "a snapshot given as a literal is refused" 1 "$work/snap.toml" "okio = 3.10.0-SNAPSHOT"
sed 's/"3.9.0"/"3.10.0-RC1"/' "$work/stable.toml" > "$work/rc.toml"
check "an rc is refused" 1 "$work/rc.toml" "PRERELEASE_DEPENDENCY"
sed 's/version.ref = "buffer"/version.ref = "gone"/' "$work/stable.toml" > "$work/dangling.toml"
check "a version.ref that names nothing is refused, not skipped" 1 "$work/dangling.toml" "is not in [versions]"
check "a missing catalog is refused" 1 "$work/none.toml" "CATALOG_MISSING"
[ $fail -eq 0 ] && echo "refuse-prerelease-deps: all passed"
exit $fail
