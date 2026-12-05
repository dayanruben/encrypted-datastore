#!/usr/bin/env python3
"""Fetch the published bytes for the coordinates of a local Maven publication."""

from html.parser import HTMLParser
from pathlib import Path
import re
import shutil
import sys
from urllib.request import urlopen

CENTRAL = "https://repo.maven.apache.org/maven2"


class DirectoryListing(HTMLParser):
    def __init__(self):
        super().__init__()
        self.links = set()

    def handle_starttag(self, tag, attrs):
        if tag == "a":
            link = dict(attrs).get("href")
            if link:
                self.links.add(link)


def fetch_release(local_repo, version, output, base_url=CENTRAL, open_url=urlopen):
    if not re.fullmatch(r"[0-9][a-zA-Z0-9._-]*", version):
        raise ValueError("Invalid release version")

    coordinates = sorted((local_repo / "com/dayanruben").glob(f"*/{version}"))
    if not coordinates:
        raise ValueError(f"No local Maven coordinates for {version}")

    for directory in coordinates:
        artifact_id = directory.parent.name
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]*", artifact_id):
            raise ValueError(f"Invalid artifact ID: {artifact_id}")
        relative = directory.relative_to(local_repo)
        url = f"{base_url}/{relative.as_posix()}"
        listing = DirectoryListing()
        with open_url(f"{url}/", timeout=30) as response:
            listing.feed(response.read().decode("utf-8"))

        filename = re.compile(re.escape(f"{artifact_id}-{version}") + r"[-.][a-zA-Z0-9._-]+")
        files = {link for link in listing.links if filename.fullmatch(link) and not link.endswith(".asc")}
        expected = {path.name for path in directory.iterdir() if path.is_file() and path.suffix != ".asc"}
        if not expected or expected - files:
            raise ValueError(f"Incomplete Central publication for {artifact_id}: missing {sorted(expected - files)}")

        destination = output / relative
        destination.mkdir(parents=True, exist_ok=True)
        for name in sorted(files):
            with open_url(f"{url}/{name}", timeout=30) as source, (destination / name).open("wb") as target:
                shutil.copyfileobj(source, target)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit("usage: fetch_maven_release.py <local-repo-dir> <version> <out-dir>")
    fetch_release(Path(sys.argv[1]), sys.argv[2], Path(sys.argv[3]))
