#!/usr/bin/env python3
"""Flag public-key cryptography in Kotlin library source sets."""

import argparse
from pathlib import Path
import re

TOKENS = re.compile(r'''"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|//[^\n]*|/\*''')
BLOCK_MARKERS = re.compile(r"/\*|\*/")
FORBIDDEN = tuple(map(re.compile, (
    r"\bKeyPairGenerator\b",
    r"\bKeyAgreement\b",
    r"\bjava\.security\.Signature\b",
    r"\bKEY_ALGORITHM_(EC|RSA)\b",
    r'"(RSA|EC|ECDSA|ECDH|Ed25519|X25519|XDH|DSA|DH)(/|")',
    r"\bSecKeyCreateRandomKey\b",
    r"\bkSecAttrKeyType(EC|RSA|ECSECPrimeRandom)\b",
    r"\balgorithms\.(RSA|ECDSA|ECDH|EdDSA|XDH)\b",
    r"\b(Hybrid(Encrypt|Decrypt)|PublicKeySign|PublicKeyVerify)\b",
    r"\b(Mlkem|MLKEM|MlDsa|MLDSA|ML_KEM|ML_DSA)\w*",
)))


def block_comment_end(source, start):
    depth = 1
    for marker in BLOCK_MARKERS.finditer(source, start):
        depth += 1 if marker.group() == "/*" else -1
        if depth == 0:
            return marker.end()
    return len(source)


def without_comments(source):
    # Keep strings intact for algorithm-name checks and preserve source line numbers.
    parts = []
    cursor = 0
    while token := TOKENS.search(source, cursor):
        parts.append(source[cursor:token.start()])
        cursor = token.end()
        if token.group() == "/*":
            cursor = block_comment_end(source, cursor)
        value = source[token.start():cursor]
        parts.append(re.sub(r"[^\n]", " ", value) if value.startswith(("//", "/*")) else value)
    parts.append(source[cursor:])
    return "".join(parts)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", nargs="?", type=Path, default=Path("."))
    root = parser.parse_args().root
    if not root.is_dir():
        parser.error(f"source root is not a directory: {root}")
    sources = set(root.glob("**/src/*Main/**/*.kt")) | set(root.glob("**/src/main/**/*.kt"))
    found = False
    for path in sorted(sources):
        if "build" in path.relative_to(root).parts:
            continue
        for number, line in enumerate(without_comments(path.read_text(encoding="utf-8")).splitlines(), 1):
            for pattern in FORBIDDEN:
                if pattern.search(line):
                    print(f"{path}:{number}: {pattern.pattern}")
                    found = True
    if found:
        return 1
    print("No public-key cryptography in library sources.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
