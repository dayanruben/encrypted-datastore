#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077

root=$(cd -- "$(dirname -- "$0")/.." && pwd)
openssl_cmd=${OPENSSL:-openssl}
pubkey=${RELEASE_MLDSA87_PUBLIC_KEY:-"$root/docs/release-signing/ml-dsa-87.pub.pem"}

fail() {
    echo "Release signing: $*" >&2
    exit 1
}

check_only=false
if [[ $# -eq 1 && $1 == --check-key ]]; then
    check_only=true
elif [[ $# -ne 3 ]]; then
    fail "usage: sign_release.sh <maven-repo-dir> <version> <out-dir> or sign_release.sh --check-key"
fi

[[ -n ${RELEASE_MLDSA87_PRIVATE_KEY:-} ]] || fail "RELEASE_MLDSA87_PRIVATE_KEY is not set"
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
printf '%s\n' "$RELEASE_MLDSA87_PRIVATE_KEY" > "$tmp/private.pem"
unset RELEASE_MLDSA87_PRIVATE_KEY

openssl_version=$("$openssl_cmd" version)
version_pattern='^OpenSSL ([0-9]+)\.([0-9]+)\.'
if [[ ! $openssl_version =~ $version_pattern ]] ||
    (( BASH_REMATCH[1] < 3 || (BASH_REMATCH[1] == 3 && BASH_REMATCH[2] < 5) )); then
    fail "OpenSSL 3.5 or newer is required"
fi

"$openssl_cmd" pkey -pubin -in "$pubkey" -text -noout > "$tmp/public-info"
IFS= read -r public_info < "$tmp/public-info"
[[ $public_info == ML-DSA-87* ]] || fail "expected an ML-DSA-87 public key"
"$openssl_cmd" pkey -in "$tmp/private.pem" -passin pass: -pubout -outform DER -out "$tmp/derived.der"
"$openssl_cmd" pkey -pubin -in "$pubkey" -outform DER -out "$tmp/expected.der"
cmp -s "$tmp/derived.der" "$tmp/expected.der" || fail "private and public keys do not match"

if "$check_only"; then
    exit 0
fi

python3 - "$1" "$2" > "$tmp/SHA512SUMS" <<'PY'
import hashlib
from pathlib import Path
import re
import sys

root = Path(sys.argv[1])
version = sys.argv[2]
if not re.fullmatch(r"[0-9][a-zA-Z0-9._-]*", version):
    raise SystemExit("Invalid release version")
files = sorted(
    path.relative_to(root).as_posix()
    for directory in (root / "com/dayanruben").glob(f"*/{version}")
    for path in directory.rglob("*")
    if path.is_file() and path.suffix != ".asc"
)
if not files:
    raise SystemExit(f"No Maven artifacts for {version}")
for name in files:
    if not re.fullmatch(r"[a-zA-Z0-9._/-]+", name):
        raise SystemExit(f"Unexpected Maven path: {name!r}")
    with (root / name).open("rb") as artifact:
        digest = hashlib.sha512()
        for chunk in iter(lambda: artifact.read(1024 * 1024), b""):
            digest.update(chunk)
    print(f"{digest.hexdigest()}  {name}")
PY

"$openssl_cmd" pkeyutl -sign -inkey "$tmp/private.pem" -rawin \
    -in "$tmp/SHA512SUMS" -out "$tmp/SHA512SUMS.mldsa87.sig"
"$openssl_cmd" pkeyutl -verify -pubin -inkey "$pubkey" -rawin \
    -in "$tmp/SHA512SUMS" -sigfile "$tmp/SHA512SUMS.mldsa87.sig"

mkdir -p -- "$3"
cp -- "$tmp/SHA512SUMS" "$tmp/SHA512SUMS.mldsa87.sig" "$3/"
