#!/usr/bin/env bash
# Compares what each published module says it has with what is published:
#
#   check-published-targets.sh <maven repo> <group path> <artifact prefix>      e.g. /tmp/maven-local com/ditchoom mqtt-
#
# - every variant a root .module file points to (`available-at`) is there, with its own .module file, and with its .klib when it is a
#   Kotlin/Native target;
# - every artifact published beside a root module (mqtt-core-iosarm64) is named by that root's .module file.
#
# Nothing is listed here: a target added to or dropped from a build cannot leave a wrong promise in the metadata without this failing.
set -euo pipefail

[ $# -eq 3 ] || { echo "usage: $0 <maven repo> <group path> <artifact prefix>" >&2; exit 2; }
base="$1/$2"
prefix="$3"
failures=0
roots=0

fail() {
  echo "FAIL: $*"
  failures=$((failures + 1))
}

# The root modules: those whose .module file sends a consumer on to another module.
root_names=()
for dir in "$base/$prefix"*/; do
  name=$(basename "$dir")
  for module in "$dir"*/"$name"-*.module; do
    [ -f "$module" ] || continue
    if jq -e '[.variants[] | select(has("available-at"))] | length > 0' "$module" > /dev/null; then
      root_names+=("$name")
      break
    fi
  done
done
[ "${#root_names[@]}" -gt 0 ] || { echo "FAIL: no root module named $prefix* under $base"; exit 1; }

for root in "${root_names[@]}"; do
  for versioned in "$base/$root"/*/; do
    version=$(basename "$versioned")
    metadata="$versioned$root-$version.module"
    [ -f "$metadata" ] || continue
    roots=$((roots + 1))
    named=$(jq -r '.variants[] | select(has("available-at")) | [."available-at".module, (.attributes["org.jetbrains.kotlin.native.target"] // "-")] | @tsv' "$metadata" | sort -u)
    while IFS=$'\t' read -r target native; do
      files="$base/$target/$version/$target-$version"
      if [ ! -f "$files.module" ]; then
        fail "$root $version names $target, which is not published"
      elif [ "$native" != "-" ] && [ ! -f "$files.klib" ]; then
        fail "$root $version names $target ($native), which has no .klib"
      fi
    done <<< "$named"
    # What is published beside it. The longest root that a name starts with is its own.
    for dir in "$base/$root"-*/"$version"/; do
      [ -d "$dir" ] || continue
      artifact=$(basename "$(dirname "$dir")")
      owner=""
      for other in "${root_names[@]}"; do
        case "$artifact" in "$other" | "$other"-*) [ "${#other}" -gt "${#owner}" ] && owner="$other" ;; esac
      done
      [ "$owner" = "$root" ] && [ "$artifact" != "$root" ] || continue
      cut -f1 <<< "$named" | grep -qxF "$artifact" || fail "$artifact $version is published, and $root names no such target"
    done
    echo "$root $version: $(cut -f1 <<< "$named" | sort -u | grep -c .) targets named"
  done
done

if [ "$failures" -gt 0 ]; then
  echo "$failures wrong promise(s) in the metadata of $roots module version(s)"
  exit 1
fi
echo "ok: the metadata of $roots module version(s) names what is published, and nothing else"
