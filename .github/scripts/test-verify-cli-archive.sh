#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
verifier="$root/.github/scripts/verify-cli-archive.sh"
fixture="$root/.github/scripts/fixtures/truncated-cli.zip"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

python3 - "$tmp/good.zip" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("spectre/bin/spectre", "launcher")
    z.writestr("spectre/lib/app.jar", b"jar-bytes" * 100)
PY

bash "$verifier" "$tmp/good.zip" --record
bash "$verifier" "$tmp/good.zip" --expect-sha256 "$tmp/good.zip.sha256" --expect-size "$tmp/good.zip.bytes"
printf 'recorded sidecars: '; test -s "$tmp/good.zip.sha256" && test -s "$tmp/good.zip.bytes"

# A truncated ZIP that exists on disk must fail, even if its own truncated checksum matches.
cp "$tmp/good.zip" "$tmp/truncated.zip"
python3 - "$tmp/truncated.zip" <<'PY'
import os,sys
size=os.path.getsize(sys.argv[1])
with open(sys.argv[1],'r+b') as f: f.truncate(size-12)
PY
if bash "$verifier" "$tmp/truncated.zip" >"$tmp/truncated.out" 2>&1; then
  echo "truncated archive unexpectedly passed" >&2; cat "$tmp/truncated.out" >&2; exit 1
fi
grep -q "truncated ZIP" "$tmp/truncated.out"

# Checked-in truncated fixture must fail too.
if bash "$verifier" "$fixture" >"$tmp/fixture.out" 2>&1; then
  echo "checked-in truncated fixture unexpectedly passed" >&2; exit 1
fi

# A checksum or byte mismatch against recorded sidecars must fail.
printf 'deadbeef\n' > "$tmp/good.zip.sha256"
if bash "$verifier" "$tmp/good.zip" --expect-sha256 "$tmp/good.zip.sha256" >/dev/null 2>&1; then
  echo "checksum mismatch unexpectedly passed" >&2; exit 1
fi
printf '1\n' > "$tmp/good.zip.bytes"
if bash "$verifier" "$tmp/good.zip" --expect-size "$tmp/good.zip.bytes" >/dev/null 2>&1; then
  echo "size mismatch unexpectedly passed" >&2; exit 1
fi
echo "verify-cli-archive contract: pass"
