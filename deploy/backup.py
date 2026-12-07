#!/usr/bin/env python3
"""Create a consistent SQLite backup while the campus demo keeps running."""
import argparse
import os
from pathlib import Path
import sqlite3
from datetime import datetime, timezone


def backup(source, destination):
    source = Path(source).resolve(strict=True)
    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True, mode=0o700)
    name = "campus-" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ") + ".sqlite3"
    result = destination / name
    partial = result.with_suffix(".partial")
    try:
        descriptor = os.open(partial, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        os.close(descriptor)
        with sqlite3.connect(source.as_uri() + "?mode=ro", uri=True) as original:
            with sqlite3.connect(partial) as snapshot:
                original.backup(snapshot, pages=256)
                if snapshot.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                    raise RuntimeError("Backup integrity check failed")
        os.replace(partial, result)
    except BaseException:
        partial.unlink(missing_ok=True)
        raise
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", default="/var/lib/campus-circulation/demo.db")
    parser.add_argument("--destination", default="/var/backups/campus-circulation")
    args = parser.parse_args()
    print(backup(args.source, args.destination))
