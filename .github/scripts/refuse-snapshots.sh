#!/usr/bin/env bash
# refuse-snapshots.sh <maven folder>: fails when anything in it is a snapshot or needs one. Maven Central keeps no snapshots, so nobody could
# resolve such a release; it was built against something that only one machine had.
set -euo pipefail
root="$1"
described=$(find "$root" -type f \( -name '*.pom' -o -name '*.module' \) | wc -l)
if [ "$described" -eq 0 ]; then
  echo "::error::no .pom and no .module in $root, so there is nothing to read the versions from"
  exit 1
fi
found=$(find "$root" -type f \( -name '*.pom' -o -name '*.module' \) -exec grep -HnE -- '-SNAPSHOT(<|")' {} + || true)
if [ -n "$found" ]; then
  echo "$found" | head -40
  echo "::error::the release is a snapshot or depends on one (see above)"
  exit 1
fi
echo "$described descriptions, no snapshot"
