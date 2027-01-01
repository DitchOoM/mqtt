#!/usr/bin/env bash
# Tests refuse-snapshots.sh, and that the job which uploads to Maven Central runs it before it signs.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
script="$root/.github/scripts/refuse-snapshots.sh"
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
fail=0
check() { # name, wanted exit code, folder
  bash "$script" "$3" > "$work/out" 2>&1; rc=$?
  if [ "$rc" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1: exit $rc, wanted $2"; cat "$work/out"; fail=1; fi
}
mkdir -p "$work/clean" "$work/pom" "$work/module" "$work/empty"
echo '<dependency><artifactId>udp</artifactId><version>5.0.0-alpha11</version></dependency>' > "$work/clean/a.pom"
echo '{"module": "udp", "version": {"requires": "5.0.0-alpha11"}}' > "$work/clean/a.module"
cp "$work/clean"/* "$work/pom"; cp "$work/clean"/* "$work/module"
echo '<dependency><artifactId>udp</artifactId><version>5.0.0-x-SNAPSHOT</version></dependency>' > "$work/pom/b.pom"
echo '{"module": "udp", "version": {"requires": "5.0.0-x-SNAPSHOT"}}' > "$work/module/b.module"
check "released versions pass" 0 "$work/clean"
check "a snapshot in a .pom is refused" 1 "$work/pom"
check "a snapshot in a .module is refused" 1 "$work/module"
check "a folder without descriptions is refused" 1 "$work/empty"
workflow="$root/.github/workflows/publish-to-central.yaml"
guard=$(grep -n 'refuse-snapshots.sh /tmp/maven-repo' "$workflow" | head -1 | cut -d: -f1)
sign=$(grep -n 'name: Sign all artifacts' "$workflow" | cut -d: -f1)
if [ -n "$guard" ] && [ "$guard" -lt "$sign" ]; then echo "ok   the upload job runs it before it signs"; else echo "FAIL the upload job does not run it before it signs"; fail=1; fi
[ $fail -eq 0 ] && echo "refuse-snapshots: all passed"
exit $fail
