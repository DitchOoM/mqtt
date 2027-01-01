#!/usr/bin/env bash
#
# Tests for release-promote.sh: the manifest, the size limit, the hash verification and the typed refusals.
# `gh` and `curl` are fakes on PATH.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../release-promote.sh"
pass=0; fail=0
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT

check() { # <name> <want-exit> <got-exit> <output> [<must-contain>]
  local name="$1" want="$2" got="$3" out="$4" needle="${5:-}"
  if [ "$want" != "$got" ]; then echo "FAIL: $name — exit $got, wanted $want"; echo "$out" | sed 's/^/    /'; fail=$((fail + 1)); return; fi
  if [ -n "$needle" ] && ! grep -qF -- "$needle" <<<"$out"; then echo "FAIL: $name — output missing '$needle'"; echo "$out" | sed 's/^/    /'; fail=$((fail + 1)); return; fi
  echo "ok: $name"; pass=$((pass + 1))
}
run() { OUT="$(PATH="$work/bin:$PATH" GITHUB_REPOSITORY=o/r bash "$script" "$@" 2>&1)"; RC=$?; }

mkdir -p "$work/bin" "$work/repo/com/ditchoom/mqtt-core/4.0.0-alpha04"
echo jar >"$work/repo/com/ditchoom/mqtt-core/4.0.0-alpha04/mqtt-core-4.0.0-alpha04.jar"
echo pom >"$work/repo/com/ditchoom/mqtt-core/4.0.0-alpha04/mqtt-core-4.0.0-alpha04.pom"
SHA=aaaaaaaa; M="$work/m.json"

# manifest + verify
run manifest "$work/repo" "$M" 4.0.0-alpha04 04 $SHA refs/heads/x 1
check "manifest lists the files" 0 "$RC" "$OUT" "2 files"
run verify-manifest "$M" 4.0.0-alpha04 04 $SHA
check "a matching manifest verifies" 0 "$RC" "$OUT" "manifest ok"
run verify-manifest "$M" 4.0.0-alpha04 04 bbbbbbbb
check "another commit is SHA_MISMATCH" 1 "$RC" "$OUT" "title=SHA_MISMATCH"
run verify-manifest "$M" 4.0.0-alpha05 05 $SHA
check "another version is refused" 1 "$RC" "$OUT" "title=MANIFEST_INVALID"
echo '{}' >"$work/bad.json"
run verify-manifest "$work/bad.json" 4.0.0-alpha04 04 $SHA
check "a malformed manifest is refused" 1 "$RC" "$OUT" "title=MANIFEST_INVALID"
run verify-files "$M" "$work/repo"
check "untouched files verify" 0 "$RC" "$OUT" "matches its manifest"
echo tampered >>"$work/repo/com/ditchoom/mqtt-core/4.0.0-alpha04/mqtt-core-4.0.0-alpha04.jar"
run verify-files "$M" "$work/repo"
check "a changed file is HASH_MISMATCH" 1 "$RC" "$OUT" "title=HASH_MISMATCH"
echo jar >"$work/repo/com/ditchoom/mqtt-core/4.0.0-alpha04/mqtt-core-4.0.0-alpha04.jar"
echo extra >"$work/repo/extra.txt"
run verify-files "$M" "$work/repo"
check "an extra file is HASH_MISMATCH" 1 "$RC" "$OUT" "does not list"
rm "$work/repo/extra.txt"; rm "$work/repo/com/ditchoom/mqtt-core/4.0.0-alpha04/mqtt-core-4.0.0-alpha04.pom"
run verify-files "$M" "$work/repo"
check "a missing file is HASH_MISMATCH" 1 "$RC" "$OUT" "missing from the bundle"
echo pom >"$work/repo/com/ditchoom/mqtt-core/4.0.0-alpha04/mqtt-core-4.0.0-alpha04.pom"

# size limit
OUT="$(PROMOTE_MAX_BYTES=3 bash "$script" manifest "$work/repo" "$work/big.json" 4.0.0-alpha04 04 $SHA r 1 2>&1)"; RC=$?
check "an oversized bundle fails early" 1 "$RC" "$OUT" "title=BUNDLE_TOO_LARGE"

# find
gh_fake() { printf '#!/usr/bin/env bash\n%s\n' "$1" >"$work/bin/gh"; chmod +x "$work/bin/gh"; }
art() { echo "{\"artifacts\":[$1]}"; }
RUNOK='{"conclusion":"success","status":"completed","head_sha":"aaaaaaaa","event":"workflow_dispatch","path":".github/workflows/alpha.yaml"}'
gh_fake "case \"\$2\" in *artifacts*) echo '$(art '')';; esac"
run find 04 $SHA
check "no dry run is NO_MATCHING_DRY_RUN" 1 "$RC" "$OUT" "title=NO_MATCHING_DRY_RUN"
gh_fake "case \"\$2\" in *artifacts*) echo '$(art '{"expired":true,"workflow_run":{"id":7}}')';; esac"
run find 04 $SHA
check "expired artifacts are ARTIFACTS_EXPIRED" 1 "$RC" "$OUT" "title=ARTIFACTS_EXPIRED"
gh_fake "case \"\$2\" in *artifacts*) echo '$(art '{"expired":false,"workflow_run":{"id":8}},{"expired":false,"workflow_run":{"id":7}}')';; */runs/8) echo '{\"conclusion\":\"failure\",\"status\":\"completed\",\"head_sha\":\"aaaaaaaa\",\"event\":\"workflow_dispatch\",\"path\":\"alpha.yaml\"}';; */runs/7) echo '$RUNOK';; esac"
run find 04 $SHA
check "the newest SUCCESSFUL dry run is picked" 0 "$RC" "$OUT" "7"
gh_fake "case \"\$2\" in *artifacts*) echo '$(art '{"expired":false,"workflow_run":{"id":8}}')';; */runs/8) echo '{\"conclusion\":\"failure\",\"status\":\"completed\",\"head_sha\":\"aaaaaaaa\",\"event\":\"workflow_dispatch\",\"path\":\"alpha.yaml\"}';; esac"
run find 04 $SHA
check "only failed dry runs is DRY_RUN_NOT_SUCCESSFUL" 1 "$RC" "$OUT" "title=DRY_RUN_NOT_SUCCESSFUL"
gh_fake "case \"\$2\" in *artifacts*) echo '$(art '{"expired":false,"workflow_run":{"id":7}}')';; esac"
run find 04 $SHA 99
check "a named run that staged nothing is NO_MATCHING_DRY_RUN" 1 "$RC" "$OUT" "title=NO_MATCHING_DRY_RUN"

# head-matches
gh_fake 'echo aaaaaaaa'
run head-matches refs/heads/integrate/4.0-alpha04 $SHA
check "the ref head is this commit" 0 "$RC" "$OUT" "is at"
gh_fake 'echo cccccccc'
run head-matches refs/heads/integrate/4.0-alpha04 $SHA
check "a moved ref is REF_MOVED" 1 "$RC" "$OUT" "title=REF_MOVED"
# gh prints a 5xx's body on stdout: an unanswered request is not a ref that moved there.
gh_fake 'echo "{\"message\":\"Server Error\"}"; exit 1'
run head-matches refs/heads/integrate/4.0-alpha04 $SHA
check "an API error is REF_UNREADABLE, not a moved ref" 1 "$RC" "$OUT" "title=REF_UNREADABLE"

# central-absent
for code in 404:0 200:1 503:1; do
  printf '#!/usr/bin/env bash\necho %s\n' "${code%%:*}" >"$work/bin/curl"; chmod +x "$work/bin/curl"
  run central-absent 4.0.0-alpha04
  check "Central answering ${code%%:*}" "${code##*:}" "$RC" "$OUT"
done

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
