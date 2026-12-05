#!/usr/bin/env bash
set -euo pipefail
umask 077

root=$(cd -- "$(dirname -- "$0")/.." && pwd)
openssl_cmd=${OPENSSL:-openssl}
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT

version=9.9.9
artifact="com/dayanruben/x/$version/x-$version"
mkdir -p "$tmp/repo/$(dirname "$artifact")" "$tmp/repo/com/dayanruben/x/8.8.8"
printf 'jar content\n' > "$tmp/repo/$artifact.jar"
printf 'pom content\n' > "$tmp/repo/$artifact.pom"
printf 'signature\n' > "$tmp/repo/$artifact.pom.asc"
printf 'earlier version\n' > "$tmp/repo/com/dayanruben/x/8.8.8/ignored.pom"

"$openssl_cmd" genpkey -algorithm ML-DSA-87 -out "$tmp/key"
"$openssl_cmd" pkey -in "$tmp/key" -pubout -out "$tmp/public.pem"
export RELEASE_MLDSA87_PRIVATE_KEY
RELEASE_MLDSA87_PRIVATE_KEY=$(<"$tmp/key")
export RELEASE_MLDSA87_PUBLIC_KEY="$tmp/public.pem"

bash "$root/scripts/sign_release.sh" --check-key
bash "$root/scripts/sign_release.sh" "$tmp/repo" "$version" "$tmp/signed"
manifest="$tmp/signed/SHA512SUMS"
signature="$tmp/signed/SHA512SUMS.mldsa87.sig"

awk '{print $2}' "$manifest" > "$tmp/actual-paths"
printf '%s\n' "$artifact.jar" "$artifact.pom" > "$tmp/expected-paths"
cmp "$tmp/expected-paths" "$tmp/actual-paths"
"$openssl_cmd" pkeyutl -verify -pubin -inkey "$tmp/public.pem" -rawin -in "$manifest" -sigfile "$signature"
(cd "$tmp/repo" && shasum -a 512 -c "$manifest")
printf X | dd of="$tmp/repo/$artifact.jar" bs=1 count=1 conv=notrunc 2>/dev/null
if (cd "$tmp/repo" && shasum -a 512 -c "$manifest" >/dev/null 2>&1); then
    echo "Tampered artifact passed verification" >&2
    exit 1
fi

"$openssl_cmd" genpkey -algorithm ML-DSA-87 -out "$tmp/other"
if RELEASE_MLDSA87_PRIVATE_KEY=$(<"$tmp/other") bash "$root/scripts/sign_release.sh" "$tmp/repo" "$version" "$tmp/wrong"; then
    echo "Mismatched key was accepted" >&2
    exit 1
fi
test ! -e "$tmp/wrong/SHA512SUMS.mldsa87.sig"
if RELEASE_MLDSA87_PRIVATE_KEY= bash "$root/scripts/sign_release.sh" --check-key; then
    echo "Missing private key was accepted" >&2
    exit 1
fi

"$openssl_cmd" genpkey -algorithm ML-DSA-65 -out "$tmp/weaker"
"$openssl_cmd" pkey -in "$tmp/weaker" -pubout -out "$tmp/weaker.pem"
if RELEASE_MLDSA87_PRIVATE_KEY=$(<"$tmp/weaker") RELEASE_MLDSA87_PUBLIC_KEY="$tmp/weaker.pem" \
    bash "$root/scripts/sign_release.sh" --check-key; then
    echo "A different ML-DSA parameter set was accepted" >&2
    exit 1
fi

# Preflight and actual signing must use the same noninteractive key-loading options.
"$openssl_cmd" pkcs8 -topk8 -in "$tmp/key" -passout pass: -out "$tmp/encrypted.pem"
RELEASE_MLDSA87_PRIVATE_KEY=$(<"$tmp/encrypted.pem") bash "$root/scripts/sign_release.sh" --check-key </dev/null
RELEASE_MLDSA87_PRIVATE_KEY=$(<"$tmp/encrypted.pem") \
    bash "$root/scripts/sign_release.sh" "$tmp/repo" "$version" "$tmp/encrypted-signed" </dev/null
test -s "$tmp/encrypted-signed/SHA512SUMS.mldsa87.sig"

# The retry path uses local coordinates and downloads every listed published payload.
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH="$root/scripts" python3 - "$tmp" <<'PYTHON'
import sys
from pathlib import Path
from urllib.request import urlopen

from fetch_maven_release import fetch_release


def open_fixture(url, **kwargs):
    return urlopen(url + "index.html" if url.endswith("/") else url, **kwargs)


root = Path(sys.argv[1])
relative = Path("com/dayanruben/x/9.9.9")
central = root / "central" / relative
central.mkdir(parents=True)
(central / "x-9.9.9.jar").write_bytes(b"published jar bytes")
(central / "x-9.9.9.pom").write_bytes(b"published POM bytes")
(central / "x-9.9.9.jar.sha1").write_bytes(b"published checksum")
(central / "index.html").write_text(
    '<a href="../">Parent</a><a href="x-9.9.9.jar">Jar</a><a href="x-9.9.9.pom">POM</a>'
    '<a href="x-9.9.9.jar.sha1">Checksum</a><a href="x-9.9.9.jar.asc">GPG</a>'
)
central_url = (root / "central").as_uri()
result = root / "fetched"
fetch_release(root / "repo", "9.9.9", result, central_url, open_fixture)
assert {p.name for p in (result / relative).iterdir()} == {
    "x-9.9.9.jar", "x-9.9.9.pom", "x-9.9.9.jar.sha1"
}
assert (result / relative / "x-9.9.9.jar").read_bytes() == b"published jar bytes"

(root / "repo" / relative / "x-9.9.9-sources.jar").touch()
try:
    fetch_release(root / "repo", "9.9.9", root / "incomplete", central_url, open_fixture)
except ValueError as error:
    assert "x-9.9.9-sources.jar" in str(error)
else:
    raise AssertionError("Expected an incomplete Central publication to fail")
PYTHON

echo "release signing self-test passed"
