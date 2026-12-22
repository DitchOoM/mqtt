#!/usr/bin/env bash
# check-published-targets.sh against small repositories made here: a right one, and one for each way the metadata and the files can differ.
set -euo pipefail
script="$(cd "$(dirname "$0")/.." && pwd)/check-published-targets.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failed=0

# repo <name> <root> <target:native>...   a root module that names each target, and the targets' files
repo() {
  local base="$work/$1/com/x" root=$2 variants="" t name native
  shift 2
  mkdir -p "$base/$root/1.0"
  for t in "$@"; do
    name=${t%%:*} native=${t#*:}
    variants+="{\"name\":\"$name\",\"attributes\":{$([ "$native" = - ] || echo "\"org.jetbrains.kotlin.native.target\":\"$native\"")},\"available-at\":{\"module\":\"$root-$name\"}},"
    mkdir -p "$base/$root-$name/1.0"
    echo '{"variants":[{"name":"own"}]}' > "$base/$root-$name/1.0/$root-$name-1.0.module"
    [ "$native" = - ] || touch "$base/$root-$name/1.0/$root-$name-1.0.klib"
  done
  echo "{\"variants\":[${variants%,}]}" > "$base/$root/1.0/$root-1.0.module"
}

# expect <what> <status> <text in the output> <repo>
expect() {
  local out status=0
  out=$("$script" "$work/$4" com/x m- 2>&1) || status=$?
  if [ "$status" = "$2" ] && grep -qF "$3" <<< "$out"; then
    echo "ok   $1"
  else
    echo "FAIL $1: status $status, output:"
    echo "$out"
    failed=1
  fi
}

repo right m-core jvm:- iosarm64:ios_arm64
expect "what is named is published" 0 "ok: the metadata" right

repo dropped m-core jvm:- iosarm64:ios_arm64 macosx64:macos_x64
rm -r "$work/dropped/com/x/m-core-macosx64"
expect "a target named and not published" 1 "names m-core-macosx64, which is not published" dropped

repo noklib m-core iosarm64:ios_arm64
rm "$work/noklib/com/x/m-core-iosarm64/1.0/m-core-iosarm64-1.0.klib"
expect "a native target without its klib" 1 "names m-core-iosarm64 (ios_arm64), which has no .klib" noklib

repo unnamed m-core jvm:-
mkdir -p "$work/unnamed/com/x/m-core-watchosdevicearm64/1.0"
echo '{"variants":[]}' > "$work/unnamed/com/x/m-core-watchosdevicearm64/1.0/m-core-watchosdevicearm64-1.0.module"
expect "a target published and not named" 1 "m-core-watchosdevicearm64 1.0 is published, and m-core names no such target" unnamed

repo two m-core jvm:-
repo two m-core-extra jvm:-
expect "a second root whose name begins with the first's is its own" 0 "of 2 module version(s)" two

mkdir -p "$work/empty/com/x"
expect "a repository without a root module" 1 "no root module" empty

[ "$failed" = 0 ] && echo "check-published-targets: all passed"
exit "$failed"
