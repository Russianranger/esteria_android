#!/usr/bin/env python3
"""Write a profile's pinned patches and build options into its server recipe.

A recipe is one file, so it carries its patches as text (config/server-recipes/<recipe>.json, "build").
The pinned kits take the same patches from profiles/<profile>/; tests/test_source_kit.py checks that
both say the same. Run this after changing a patch: python3 tools/server_recipe_patches.py
"""
from __future__ import annotations

import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RECIPES = {
    'esteria-custom': ('esteria', ['-DELUNA=ON', '-DLUA_VERSION=lua52', '-DLUA_STATIC=ON', '-DNOPCH=1']),
    'fta': ('fta', ['-DLUA_VERSION=lua52', '-DLUA_STATIC=ON', '-DCMAKE_CXX_FLAGS=-Wno-changes-meaning']),
}


def build(profile: str, options: list) -> dict:
    folder = ROOT / 'profiles' / profile
    lock = json.loads((folder / 'sources.lock.json').read_text())
    return dict(options=options, patches=[
        dict(name=Path(row['path']).name, directory=row.get('submodule', '.'), text=(folder / row['path']).read_text())
        for row in lock['sources']['server']['patches']])


def text(document: dict) -> str:
    """The file as people edit it, with the build section last and every patch on a line of its own."""
    path = ROOT / 'config/server-recipes' / (document['id'] + '.json')
    body = path.read_text().rstrip()
    head = body[:body.index(',\n  "build": {')] if ',\n  "build": {' in body else body[:body.rindex('\n}')]
    section = document['build']
    rows = ',\n'.join('      ' + json.dumps(row) for row in section['patches'])
    return f'{head},\n  "build": {{\n    "options": {json.dumps(section["options"])},\n    "patches": [\n{rows}\n    ]\n  }}\n}}\n'


def main() -> None:
    for recipe, (profile, options) in RECIPES.items():
        path = ROOT / 'config/server-recipes' / (recipe + '.json')
        document = json.loads(path.read_text()) | dict(build=build(profile, options))
        path.write_text(text(document))
        assert json.loads(path.read_text()) == document, recipe
        print(recipe, len(document['build']['patches']), 'patches', path.stat().st_size, 'bytes')


if __name__ == '__main__':
    main()
