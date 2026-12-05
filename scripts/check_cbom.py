#!/usr/bin/env python3
"""Check the repository's CycloneDX cryptography inventory against the release catalog."""

import json
from pathlib import Path
import tomllib

ROOT = Path(__file__).resolve().parents[1]
EXPECTED_ASSETS = {
    "AES-256-GCM (encrypted-datastore-kmp)",
    "AES-256-GCM / AES-256-GCM-HKDF-SHA512 (Tink, CNSA 2.0 policy)",
    "AES-256-GCM-HKDF-SHA256 (androidx.security-crypto)",
    "Android Keystore AES-256 key",
    "Apple Keychain AES-256 key",
    "ML-DSA-87 release signature",
    "OpenPGP RSA-4096 release signature",
}


def check():
    cbom = json.loads((ROOT / "cbom.cdx.json").read_text(encoding="utf-8"))
    if cbom["bomFormat"] != "CycloneDX" or cbom["specVersion"] != "1.6":
        raise ValueError("expected CycloneDX 1.6")
    names = set()
    for component in cbom["components"]:
        name = component["name"]
        if component["type"] != "cryptographic-asset" or not component["cryptoProperties"]["assetType"]:
            raise ValueError(f"{name} must declare a cryptographic asset type")
        if name in names:
            raise ValueError(f"duplicate asset: {name}")
        names.add(name)
    if names != EXPECTED_ASSETS:
        raise ValueError(f"missing assets: {sorted(EXPECTED_ASSETS - names)}; unexpected assets: {sorted(names - EXPECTED_ASSETS)}")

    versions = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text(encoding="utf-8"))["versions"]
    version = versions["androidx-datastore"] + "-" + versions["encrypted-datastore"]
    if cbom["metadata"]["component"]["version"] != version:
        raise ValueError(f"metadata.component.version must match Gradle catalog version {version}")


if __name__ == "__main__":
    try:
        check()
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise SystemExit(f"CBOM check failed: {error}")
    print("CBOM is valid.")
