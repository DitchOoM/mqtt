#!/usr/bin/env bash
# Decides what merged.yaml does for a push to main or a manual dispatch, and writes
#   flow        release | draft | dry-run | skip
#   gradle-args -PincrementMajor=true | -PincrementMinor=true | (empty)
#   pr-title, pr-url   of the merged PR (empty on dispatch / skip)
# to $GITHUB_OUTPUT. Only `flow` = release or draft publishes.
#
# Inputs (environment): EVENT_NAME, INPUT_BUMP, INPUT_FLOW (dispatch only), GITHUB_REPOSITORY,
# GITHUB_SHA, GITHUB_OUTPUT, GH_TOKEN (for gh). RETRY_SLEEP seconds between PR lookups (default 10).
#
# A push with no merged PR (a direct push), or a PR labelled skip-release, never publishes: the
# first yields `skip`, the second `dry-run` (build and validate only).
#
# A flow that publishes (release, draft) is refused, with no `flow` written, while a library of gradle/libs.versions.toml is a
# prerelease (refuse-prerelease-deps.sh; CATALOG overrides the path): a stable x.y.z must not make a user resolve an alpha.
# Such a version goes out through alpha.yaml.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
out() { echo "$1" >> "$GITHUB_OUTPUT"; }
publishing_flow() { # <flow>: writes it, after the prerelease guard for the two flows that publish
  bash "$here/refuse-prerelease-deps.sh" ${CATALOG:+"$CATALOG"} || exit 1
  out "flow=$1"
}

if [ "${EVENT_NAME:-}" = "workflow_dispatch" ]; then
  case "${INPUT_BUMP:-}" in
    major) out "gradle-args=-PincrementMajor=true" ;;
    minor) out "gradle-args=-PincrementMinor=true" ;;
    *) out "gradle-args=" ;;
  esac
  case "${INPUT_FLOW:-}" in
    release | draft) publishing_flow "${INPUT_FLOW}" ;;
    dry-run) out "flow=dry-run" ;;
    *) echo "::error::unknown flow '${INPUT_FLOW:-}'"; exit 1 ;;
  esac
  exit 0
fi

# Find the PR this push merged. The commit->PR association can lag the push by a few seconds,
# so retry. No merged PR into main (a direct push) means nothing to release.
pr=""
for _ in 1 2 3 4 5 6; do
  pr=$(gh api "repos/${GITHUB_REPOSITORY}/commits/${GITHUB_SHA}/pulls" \
    --jq '[.[] | select(.merged_at != null and .base.ref == "main")] | first // empty')
  [ -n "$pr" ] && break
  sleep "${RETRY_SLEEP:-10}"
done
if [ -z "$pr" ]; then
  echo "No merged PR for ${GITHUB_SHA}, skipping"
  out "flow=skip"
  exit 0
fi
pr_number=$(echo "$pr" | jq -r '.number')
out "pr-title=$(echo "$pr" | jq -r '.title' | head -n1)"
out "pr-url=$(echo "$pr" | jq -r '.html_url')"
labels=$(echo "$pr" | jq -r '.labels[].name')
has_label() { grep -qxF "$1" <<< "$labels"; }

gradle_args=""
if has_label major; then
  gradle_args="-PincrementMajor=true"
elif has_label minor; then
  gradle_args="-PincrementMinor=true"
fi
out "gradle-args=${gradle_args}"

if has_label skip-release; then
  out "flow=dry-run"
  exit 0
fi

if has_label draft-release; then
  publishing_flow draft
  exit 0
fi

# Only non-code files changed: nothing to release. Use the paginated "list PR files" API rather
# than `gh pr diff`, which hits the .diff endpoint (capped at ~20k lines / 300 files, HTTP 406).
changed_files=$(gh api --paginate "repos/${GITHUB_REPOSITORY}/pulls/${pr_number}/files" --jq '.[].filename')
for file in $changed_files; do
  case "$file" in
    .github/* | *.md | .gitignore | .editorconfig | CLAUDE.md | LICENSE | *.txt) ;;
    *)
      echo "Code file changed: $file"
      publishing_flow release
      exit 0
      ;;
  esac
done

echo "Only non-code files changed, skipping"
out "flow=skip"
