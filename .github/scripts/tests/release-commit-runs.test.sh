#!/usr/bin/env bash
#
# release-commit-runs.py: a release goes out only when every run on its commit is green or named with a reason. The fixture is what
# GitHub answered for alpha11's commit: a green dry run, a red emulator run nobody had looked at, and a publish run cancelled for it.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
script="$root/.github/scripts/release-commit-runs.py"
fixture="$root/.github/scripts/tests/fixtures/release-commit-runs/alpha11.json"
sha=c1e3c13fa00000000000000000000000000000ab
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
rc=0
ok() { echo "ok: $1"; }
bad() { echo "FAIL: $1"; echo "$out" | sed 's/^/    /'; rc=1; }
ask() { out="$(GITHUB_STEP_SUMMARY="$tmp/summary" python3 -I "$script" --sha "$sha" "$@" 2>&1)"; code=$?; }
# a runs file from the fixture, changed by a jq program
runs() { jq "$1" "$fixture" > "$tmp/$2.json"; }
wants() { if [ "$code" = "$2" ] && grep -qF -- "$3" <<< "$out"; then ok "$1"; else bad "$1 (exit $code)"; fi; }

ask --runs "$fixture"
wants "the emulator run that was red on alpha11's commit refuses" 1 "REFUSED   51234820829 Android Emulator Integration Test (push, attempt 1): failure"
wants "a cancelled run refuses" 1 "REFUSED   51246896184"
wants "the refusal is typed and names both" 1 "COMMIT_NOT_GREEN::not green on c1e3c13fa0: 51234820829, 51246896184."

ask --runs "$fixture" --accept "51234820829: the tests are fixed on another branch; 51246896184: stopped by hand"
wants "named with a reason, both go out" 0 "ACCEPTED  51234820829 Android Emulator Integration Test (push, attempt 1): failure: the tests are fixed on another branch"
if grep -qF "the tests are fixed on another branch" "$tmp/summary"; then ok "the reason is in the job summary"; else bad "the reason is not in the summary"; fi

ask --runs "$fixture" --accept "51234820829: known"
wants "one named does not name the other" 1 "not green on c1e3c13fa0: 51246896184."

for entry in "51234820829" "51234820829:" ": known"; do
  ask --runs "$fixture" --accept "$entry"; wants "'$entry' is refused: no reason, or no run" 1 "ACCEPT_WITHOUT_REASON"
done

ask --runs "$fixture" --accept "51234820829: a; 51246896184: b; 999: a slip of the finger"
wants "a named run that is not on this commit refuses" 1 "REFUSED   999 was named, and is no run on this commit"

runs '.workflow_runs |= map(.conclusion = "success")' green
ask --runs "$tmp/green.json"; wants "all green goes out" 0 "green     51234820829"
ask --runs "$tmp/green.json" --accept "51234820829: was red"; wants "a named run that is green by now is only a note" 0 "note      51234820829 was named, and is green"

runs '.workflow_runs |= map(.conclusion = "success" | if .id == 51234820829 then .status = "in_progress" | .conclusion = null else . end)' running
ask --runs "$tmp/running.json"; wants "a run still going refuses" 1 "attempt 1): in_progress"
ask --runs "$tmp/running.json" --self 51234820829; wants "the asking run is not judged" 0 "green     51234829015"

for conclusion in timed_out startup_failure action_required skipped neutral stale; do
  runs ".workflow_runs |= map(if .id == 51234820829 then .conclusion = \"$conclusion\" else .conclusion = \"success\" end)" other
  ask --runs "$tmp/other.json"; wants "'$conclusion' is not green" 1 "attempt 1): $conclusion"
done

runs '.workflow_runs |= map(select(.id == 51234829015))' alone
ask --runs "$tmp/alone.json"; wants "a commit with only its green dry run goes out" 0 "green     51234829015"

out="$(python3 -I "$script" --sha c1e3c13fa0 --runs "$fixture" 2>&1)"; code=$?
wants "a short commit id is refused, because the API answers it with no runs" 1 "NOT_A_COMMIT"

mkdir "$tmp/bin"; printf '#!/bin/sh\necho "HTTP 502" >&2\nexit 1\n' > "$tmp/bin/gh"; chmod +x "$tmp/bin/gh"
out="$(PATH="$tmp/bin:$PATH" python3 -I "$script" --repo o/r --sha "$sha" 2>&1)"; code=$?
wants "a lookup that fails refuses" 1 "RUNS_UNKNOWN"

# The publish run asks, before it looks for its dry run, and every workflow the script expects is there.
alpha="$root/.github/workflows/alpha.yaml"; out=""
asks=$(grep -n 'release-commit-runs.py --repo' "$alpha" | head -1 | cut -d: -f1); finds=$(grep -n 'name: Find the dry run' "$alpha" | cut -d: -f1)
if [ -n "$asks" ] && [ "$asks" -lt "$finds" ]; then ok "alpha.yaml asks before it finds the dry run"; else bad "alpha.yaml does not ask"; fi
for workflow in $(sed -n 's/^EXPECTED = (\(.*\))$/\1/p' "$script" | tr -d '",'); do
  if [ -f "$root/.github/workflows/$workflow" ]; then ok "$workflow exists"; else bad "$workflow does not exist"; fi
done
exit "$rc"
