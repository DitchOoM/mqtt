#!/usr/bin/env bash
#
# Build once, promote: the pieces of alpha.yaml's dry-run -> publish hand-off.
#
#   manifest  <repo-dir> <out.json> <version> <alpha> <sha> <ref> <run-id>
#       Lists every file of the validated Maven Local repo with its SHA-256 and size, and refuses a bundle over the
#       size limit (PROMOTE_MAX_BYTES, default 3 GiB) before anything is uploaded.
#   find      <alpha> <sha> [<run-id>]
#       Prints the id of the dry run to promote: the one named, or the newest successful dry run of this alpha at
#       this commit. Refuses with a typed error when there is none.
#   verify-manifest <manifest.json> <version> <alpha> <sha>
#   verify-files    <manifest.json> <repo-dir>
#       The manifest belongs to this version, alpha and commit; every file on disk is in it, with its hash, and
#       nothing on disk is missing from it or extra.
#   head-matches <ref> <sha>
#       The commit this run is on is still the head of the ref it runs on.
#   central-absent <version>
#       The version is not already on Maven Central (re-checked right before the upload).
#
# Every refusal is a typed, loud error: `::error title=CODE::message`, exit status 1. Codes: NO_MATCHING_DRY_RUN,
# ARTIFACTS_EXPIRED, DRY_RUN_NOT_SUCCESSFUL, SHA_MISMATCH, HASH_MISMATCH, MANIFEST_INVALID, BUNDLE_TOO_LARGE,
# VERSION_ALREADY_PUBLISHED, REF_MOVED.
set -euo pipefail

die() { # <CODE> <message>
  echo "::error title=$1::$2"
  exit 1
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}
size_of() { wc -c <"$1" | tr -d ' '; }

repo() { echo "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is not set}"; }

cmd_manifest() {
  local dir="$1" out="$2" version="$3" alpha="$4" sha="$5" ref="$6" run="$7"
  local max="${PROMOTE_MAX_BYTES:-3221225472}"
  [ -d "$dir" ] || die MANIFEST_INVALID "no repository directory at $dir to stage"
  local list; list="$(mktemp)"
  local total=0 count=0 path size hash
  : >"$list"
  while IFS= read -r -d '' f; do
    path="${f#"$dir"/}"
    size="$(size_of "$f")"
    hash="$(sha256_of "$f")"
    total=$((total + size)); count=$((count + 1))
    printf '%s\t%s\t%s\n' "$hash" "$size" "$path" >>"$list"
  done < <(find "$dir" -type f -print0 | sort -z)
  [ "$count" -gt 0 ] || die MANIFEST_INVALID "the repository to stage at $dir has no files"
  if [ "$total" -gt "$max" ]; then
    die BUNDLE_TOO_LARGE "the publish-ready bundle is ${total} bytes in ${count} files, over the ${max} byte limit for a promotable artifact; trim what is bundled or raise PROMOTE_MAX_BYTES knowingly"
  fi
  jq -Rn --arg version "$version" --arg alpha "$alpha" --arg sha "$sha" --arg ref "$ref" --arg run "$run" \
     --argjson total "$total" --argjson count "$count" '
    [inputs | split("\t") | {sha256: .[0], size: (.[1] | tonumber), path: .[2]}] as $files
    | {schema: 1, version: $version, alpha: $alpha, sha: $sha, ref: $ref, run_id: $run,
       file_count: $count, total_bytes: $total, files: $files}' <"$list" >"$out"
  rm -f "$list"
  echo "manifest: ${count} files, ${total} bytes -> $out"
}

cmd_find() {
  local alpha="$1" sha="$2" want_run="${3:-}"
  local name="alpha-manifest-alpha${alpha}-${sha}"
  local arts; arts="$(gh api "repos/$(repo)/actions/artifacts?name=${name}&per_page=100")"
  local rows
  rows="$(jq -r --arg run "$want_run" '
    .artifacts[] | select($run == "" or (.workflow_run.id | tostring) == $run)
    | [.workflow_run.id, .expired] | @tsv' <<<"$arts")"
  [ -n "$rows" ] || die NO_MATCHING_DRY_RUN "no dry run of alpha${alpha} at ${sha}${want_run:+ (run ${want_run})} has staged a bundle; dispatch alpha.yaml with dry_run=true on this commit first"
  local live; live="$(awk -F'\t' '$2 == "false" {print $1}' <<<"$rows")"
  [ -n "$live" ] || die ARTIFACTS_EXPIRED "the dry run(s) of alpha${alpha} at ${sha} ($(awk -F'\t' '{print $1}' <<<"$rows" | paste -sd, -)) staged bundles that have expired; re-run the dry run, then publish"
  # The API lists newest first.
  local id info not_ok=""
  for id in $live; do
    info="$(gh api "repos/$(repo)/actions/runs/${id}")"
    if jq -e --arg sha "$sha" '.conclusion == "success" and .head_sha == $sha and .event == "workflow_dispatch"
                               and (.path | endswith("alpha.yaml"))' <<<"$info" >/dev/null; then
      echo "$id"; return 0
    fi
    not_ok="${not_ok} ${id}($(jq -r '.status + "/" + (.conclusion // "none")' <<<"$info"))"
  done
  die DRY_RUN_NOT_SUCCESSFUL "the dry run(s) that staged a bundle for alpha${alpha} at ${sha} did not conclude success:${not_ok}"
}

cmd_verify_manifest() {
  local m="$1" version="$2" alpha="$3" sha="$4"
  jq -e '.schema == 1 and (.files | type == "array") and (.files | length) == .file_count' "$m" >/dev/null 2>&1 \
    || die MANIFEST_INVALID "$m is not a schema-1 manifest or its file count disagrees with its list"
  local got
  got="$(jq -r '.sha' "$m")"
  [ "$got" = "$sha" ] || die SHA_MISMATCH "the dry run's bundle was built from ${got}, this run is on ${sha}"
  got="$(jq -r '.version' "$m")"
  [ "$got" = "$version" ] || die MANIFEST_INVALID "the dry run's bundle is version ${got}, this run publishes ${version}"
  got="$(jq -r '.alpha' "$m")"
  [ "$got" = "$alpha" ] || die MANIFEST_INVALID "the dry run's bundle is alpha ${got}, this run publishes alpha ${alpha}"
  echo "manifest ok: $(jq -r '.file_count' "$m") files, $(jq -r '.total_bytes' "$m") bytes, built by run $(jq -r '.run_id' "$m")"
}

cmd_verify_files() {
  local m="$1" dir="$2" bad=0 path want got
  [ -d "$dir" ] || die HASH_MISMATCH "no bundle directory at $dir to verify"
  while IFS=$'\t' read -r want path; do
    if [ ! -f "$dir/$path" ]; then echo "::error title=HASH_MISMATCH::missing from the bundle: $path"; bad=$((bad + 1)); continue; fi
    got="$(sha256_of "$dir/$path")"
    if [ "$got" != "$want" ]; then echo "::error title=HASH_MISMATCH::$path is $got, manifest says $want"; bad=$((bad + 1)); fi
  done < <(jq -r '.files[] | [.sha256, .path] | @tsv' "$m")
  local extra
  extra="$(comm -13 <(jq -r '.files[].path' "$m" | sort) <(cd "$dir" && find . -type f | sed 's|^\./||' | sort))"
  if [ -n "$extra" ]; then
    echo "::error title=HASH_MISMATCH::files in the bundle that the manifest does not list: $(echo "$extra" | head -5 | paste -sd' ' -)"
    bad=$((bad + 1))
  fi
  [ "$bad" -eq 0 ] || die HASH_MISMATCH "${bad} problem(s) between the bundle and its manifest; refusing to sign or upload"
  echo "bundle matches its manifest: $(jq -r '.file_count' "$m") files"
}

cmd_head_matches() {
  local ref="$1" sha="$2" head
  # gh prints a failed request's body on stdout: only a request that succeeded, with a sha in it, is the head.
  head="$(gh api "repos/$(repo)/commits/${ref#refs/}" --jq .sha 2>/dev/null)" || head=""
  case "$head" in
    '' | *[!0-9a-f]*) die REF_UNREADABLE "could not read the head of ${ref} (the API did not answer with a sha); nothing is known about whether it moved" ;;
  esac
  [ "$head" = "$sha" ] || die REF_MOVED "this run is on ${sha} but ${ref} is now at ${head}; dispatch again from the current head (and dry-run it)"
  echo "${ref} is at ${sha}"
}

cmd_central_absent() {
  local version="$1" code
  code="$(curl -s -o /dev/null -w '%{http_code}' "${CENTRAL_BASE:-https://repo1.maven.org/maven2}/com/ditchoom/mqtt-core/${version}/mqtt-core-${version}.pom" || true)"
  case "$code" in
    404) echo "com.ditchoom:mqtt-core:${version} is not on Central" ;;
    200) die VERSION_ALREADY_PUBLISHED "com.ditchoom:mqtt-core:${version} is already on Maven Central" ;;
    *) die VERSION_ALREADY_PUBLISHED "Central answered HTTP ${code:-none} for ${version}; refusing to guess whether it is published" ;;
  esac
}

sub="${1:-}"; shift || true
case "$sub" in
  manifest) cmd_manifest "$@" ;;
  find) cmd_find "$@" ;;
  verify-manifest) cmd_verify_manifest "$@" ;;
  verify-files) cmd_verify_files "$@" ;;
  head-matches) cmd_head_matches "$@" ;;
  central-absent) cmd_central_absent "$@" ;;
  *) echo "usage: release-promote.sh manifest|find|verify-manifest|verify-files|head-matches|central-absent ..." >&2; exit 2 ;;
esac
