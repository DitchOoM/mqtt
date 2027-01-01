#!/usr/bin/env bash
# Tests release-flow.sh (the merged.yaml release decision) with a fake `gh` on PATH.
# A push without a merged PR, or with skip-release, must never reach flow=release|draft.
set -u
here="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin"
cat > "$work/bin/gh" <<'GH'
#!/usr/bin/env bash
# Fake gh: `gh api .../commits/<sha>/pulls` prints $FAKE_PR; `.../pulls/<n>/files` prints $FAKE_FILES.
case "$*" in
  *commits/*/pulls*) printf '%s' "${FAKE_PR:-}" ;;
  *pulls/*/files*) printf '%s\n' ${FAKE_FILES:-} ;;
  *) echo "unexpected gh $*" >&2; exit 1 ;;
esac
GH
chmod +x "$work/bin/gh"
fail=0
run() { # name expected_flow expected_args  (env set by caller)
  local name=$1 want=$2 wargs=$3 out="$work/out"; : > "$out"
  PATH="$work/bin:$PATH" GITHUB_OUTPUT="$out" GITHUB_REPOSITORY=o/r GITHUB_SHA=abc RETRY_SLEEP=0 \
    bash "$here/release-flow.sh" > "$work/log" 2>&1
  local rc=$? flow args
  flow=$(sed -n 's/^flow=//p' "$out" | tail -1); args=$(sed -n 's/^gradle-args=//p' "$out" | tail -1)
  if [ "$want" = error ] && [ $rc -ne 0 ] && [ -z "$flow" ]; then echo "ok   $name"
  elif [ "$want" != error ] && [ "$flow" = "$want" ] && { [ -z "$wargs" ] || [ "$args" = "$wargs" ]; } && [ $rc -eq 0 ]; then
    echo "ok   $name"
  else echo "FAIL $name: flow='$flow' (want $want) args='$args' rc=$rc"; cat "$work/log"; fail=1; fi
}
pr() { # labels... -> PR json
  local l=""; for x in "$@"; do l="$l{\"name\":\"$x\"},"; done
  printf '{"number":7,"title":"t","html_url":"u","merged_at":"2026-01-01T00:00:00Z","base":{"ref":"main"},"labels":[%s]}' "${l%,}"
}
# Two catalogs: every case below runs against a stable one unless it says otherwise (the prerelease guard has its own cases).
printf '[versions]\nbuffer = "7.0.0"\n[libraries]\nbuffer = { module = "com.ditchoom:buffer", version.ref = "buffer" }\n' > "$work/stable.toml"
printf '[versions]\nbuffer = "7.0.0-alpha12"\nsocket = "5.0.0-SNAPSHOT"\n[libraries]\nbuffer = { module = "com.ditchoom:buffer", version.ref = "buffer" }\nudp = { module = "com.ditchoom:udp", version.ref = "socket" }\n' > "$work/pre.toml"
export CATALOG="$work/stable.toml"
export EVENT_NAME=push INPUT_BUMP= INPUT_FLOW=
FAKE_PR="" run "push without a merged PR -> skip" skip ""
FAKE_PR="$(pr)" FAKE_FILES="src/A.kt" run "merged PR, code change -> release" release ""
FAKE_PR="$(pr)" FAKE_FILES="README.md .github/x.yaml" run "docs only -> skip" skip ""
FAKE_PR="$(pr skip-release)" FAKE_FILES="src/A.kt" run "skip-release -> dry-run, never publishes" dry-run ""
FAKE_PR="$(pr skip-release major)" FAKE_FILES="src/A.kt" run "skip-release wins over major" dry-run "-PincrementMajor=true"
FAKE_PR="$(pr draft-release)" FAKE_FILES="src/A.kt" run "draft-release -> draft" draft ""
FAKE_PR="$(pr major)" FAKE_FILES="src/A.kt" run "major label" release "-PincrementMajor=true"
FAKE_PR="$(pr minor)" FAKE_FILES="src/A.kt" run "minor label" release "-PincrementMinor=true"
FAKE_PR="$(pr major minor)" FAKE_FILES="src/A.kt" run "major beats minor" release "-PincrementMajor=true"
FAKE_PR="$(pr)" FAKE_FILES="src/A.kt" run "no label -> patch" release ""
# A stable version never depends on a prerelease: the publishing flows refuse (no flow written), the others are untouched.
CATALOG="$work/pre.toml" FAKE_PR="$(pr)" FAKE_FILES="src/A.kt" run "prerelease dependency: release refused" error ""
CATALOG="$work/pre.toml" FAKE_PR="$(pr draft-release)" FAKE_FILES="src/A.kt" run "prerelease dependency: draft refused" error ""
CATALOG="$work/pre.toml" FAKE_PR="$(pr skip-release)" FAKE_FILES="src/A.kt" run "prerelease dependency: skip-release still dry-runs" dry-run ""
CATALOG="$work/pre.toml" FAKE_PR="$(pr)" FAKE_FILES="README.md" run "prerelease dependency: docs only still skips" skip ""
export FAKE_PR="" FAKE_FILES=""
CATALOG="$work/pre.toml" EVENT_NAME=workflow_dispatch INPUT_BUMP=patch INPUT_FLOW=release run "prerelease dependency: dispatch release refused" error ""
CATALOG="$work/pre.toml" EVENT_NAME=workflow_dispatch INPUT_BUMP=patch INPUT_FLOW=draft run "prerelease dependency: dispatch draft refused" error ""
CATALOG="$work/pre.toml" EVENT_NAME=workflow_dispatch INPUT_BUMP=patch INPUT_FLOW=dry-run run "prerelease dependency: dispatch dry-run goes on" dry-run ""
EVENT_NAME=workflow_dispatch INPUT_BUMP=minor INPUT_FLOW=draft run "dispatch minor draft" draft "-PincrementMinor=true"
EVENT_NAME=workflow_dispatch INPUT_BUMP=patch INPUT_FLOW=release run "dispatch patch release" release ""
EVENT_NAME=workflow_dispatch INPUT_BUMP=patch INPUT_FLOW=bogus run "dispatch unknown flow fails" error ""
[ $fail -eq 0 ] && echo "release-flow: all passed"
exit $fail
