#!/usr/bin/env python3
"""Audit the final APK entries, including fonts contributed by Android libraries."""
import argparse
import hashlib
import json
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile

ASSETS = 'assets/am-fonts/'
MANIFEST = ASSETS + 'manifest.json'
MAGIC = (b'\0\1\0\0', b'ttcf', b'OTTO', b'true', b'wOFF', b'wOF2')


def audit(path, expected, manifest):
    found = set()
    with ZipFile(path) as apk:
        if json.loads(apk.read(MANIFEST)) != manifest:
            raise ValueError(f'{path}: incorrect font manifest')
        for entry in apk.infolist():
            name = entry.filename
            with apk.open(entry) as stream:
                header = stream.read(4)
                if not (header in MAGIC or name.lower().endswith(('.ttf', '.ttc', '.otf', '.otc', '.woff', '.woff2'))):
                    continue
                if name not in expected or name in found:
                    raise ValueError(f'{path}: unexpected font {name}')
                spec = expected[name]
                if entry.file_size != spec['bytes'] or entry.compress_type != ZIP_STORED:
                    raise ValueError(f'{path}: wrong size or compression for {name}')
                digest = hashlib.sha256(header)
                for block in iter(lambda: stream.read(1024 * 1024), b''):
                    digest.update(block)
                if digest.hexdigest() != spec['sha256']:
                    raise ValueError(f'{path}: wrong SHA-256 for {name}')
                found.add(name)
    if found != expected.keys():
        raise ValueError(f'{path}: missing fonts {expected.keys() - found}')
    print(f'{path}: {len(found)} fonts, {path.stat().st_size} bytes')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('full', type=Path)
    parser.add_argument('lite', type=Path)
    args = parser.parse_args()
    source = Path(__file__).resolve().parents[1] / 'app/src/main' / MANIFEST
    manifest = json.loads(source.read_text(encoding='utf-8'))
    fonts = {ASSETS + spec['file']: spec for spec in manifest['fonts']}
    if not fonts or len(fonts) != manifest['count'] or len(fonts) != len(manifest['fonts']):
        raise ValueError('Incomplete or duplicate font manifest')
    audit(args.full, fonts, manifest)
    audit(args.lite, {}, manifest)


if __name__ == '__main__':
    main()
