#!/usr/bin/env bash
# Verifies a native CLI ZIP archive: optional recorded checksum/byte count, ZIP central
# directory integrity, and complete entry read. Optionally records sidecars next to the archive.
#
# Usage:
#   verify-cli-archive.sh <archive> [--record] [--expect-sha256 <sha-file>] [--expect-size <bytes-file>]
set -euo pipefail

archive=""
record=false
expect_sha=""
expect_size=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --record) record=true; shift ;;
    --expect-sha256) expect_sha="${2:?missing checksum path}"; shift 2 ;;
    --expect-size) expect_size="${2:?missing byte-count path}"; shift 2 ;;
    -*) echo "unknown option: $1" >&2; exit 2 ;;
    *) [[ -z "$archive" ]] || { echo "multiple archives given" >&2; exit 2; }; archive="$1"; shift ;;
  esac
done

[[ -n "$archive" && -f "$archive" ]] || { echo "archive does not exist: ${archive:-<empty>}" >&2; exit 1; }

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    python3 - "$1" <<'PY'
import hashlib,sys
h=hashlib.sha256()
with open(sys.argv[1],'rb') as f:
    for chunk in iter(lambda:f.read(1<<20), b''): h.update(chunk)
print(h.hexdigest())
PY
  fi
}

size=$(wc -c < "$archive" | tr -d ' ')
sha=$(sha256_file "$archive")

if [[ -n "$expect_size" ]]; then
  [[ -f "$expect_size" ]] || { echo "missing recorded byte count: $expect_size" >&2; exit 1; }
  expected=$(tr -d '[:space:]' < "$expect_size")
  [[ "$size" == "$expected" ]] || {
    echo "archive byte count mismatch for $archive: got $size, recorded $expected" >&2
    exit 1
  }
fi
if [[ -n "$expect_sha" ]]; then
  [[ -f "$expect_sha" ]] || { echo "missing recorded checksum: $expect_sha" >&2; exit 1; }
  expected=$(tr -d '[:space:]' < "$expect_sha")
  [[ "$sha" == "$expected" ]] || {
    echo "archive checksum mismatch for $archive: got $sha, recorded $expected" >&2
    exit 1
  }
fi

python3 - "$archive" <<'PY'
import sys, zipfile
path = sys.argv[1]
try:
    with zipfile.ZipFile(path) as archive:
        bad = archive.testzip()
        if bad is not None:
            raise SystemExit(f"corrupt ZIP entry {bad} in {path}")
        names = archive.namelist()
        if not names:
            raise SystemExit(f"ZIP archive {path} is empty")
        print(f"verified ZIP {path}: {len(names)} entries, {archive.fp.seek(0, 2)} bytes")
except zipfile.BadZipFile as error:
    raise SystemExit(f"invalid or truncated ZIP archive {path}: {error}")
PY

if $record; then
  printf '%s\n' "$sha" > "${archive}.sha256"
  printf '%s\n' "$size" > "${archive}.bytes"
fi
