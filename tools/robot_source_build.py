#!/usr/bin/env python3
"""From a repository, a commit and a recipe to a server that runs: what the app does on the device, in CI.

Nothing here knows the server. The archives are downloaded as the app downloads them (one GitHub archive
per repository and commit), the app's own helper makes the build kit from them (runtime/source_kit.py),
the app's guest scripts build it in the shared toolchain's environment without a network, and the app's
helper unpacks the content. The helpers run in the server runtime the APK carries. Containers stand in for
PRoot; the compiled programs are used by the robot player's test and thrown away.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from runtime import server_recipe  # noqa: E402

STEPS = ('prepare', 'configure', 'compile', 'install', 'check')
RUNTIME, ENVIRONMENT = 'azm-server-runtime', 'azm-build-env'


def require(condition, reason):
    if not condition:
        raise SystemExit('robot-source-build: ' + reason)


def helper(mounts: dict, *arguments) -> list[dict]:
    command = ['docker', 'run', '--rm', '--network', 'none', '-v', f'{ROOT}:/app:ro']
    for source, target in mounts.items():
        command += ['-v', f'{source}:{target}']
    result = subprocess.run([*command, RUNTIME, '/usr/bin/python3', '-B', *arguments], capture_output=True, text=True)
    events = [json.loads(line) for line in result.stdout.splitlines() if line.startswith('{')]
    require(result.returncode == 0 and events and events[-1]['event'] == 'done', f'{arguments[0]}: {result.stdout[-2000:]}{result.stderr[-2000:]}')
    return events


def download(repository: str, commit: str, target: Path) -> Path:
    began = time.monotonic()
    subprocess.run(['curl', '-fsSL', '--retry', '5', '--retry-all-errors', '-o', str(target), f'https://github.com/{repository}/archive/{commit}.zip'], check=True)
    print(f'{repository} at {commit[:12]}: {target.stat().st_size >> 20} MB in {time.monotonic() - began:.0f} s', flush=True)
    return target


def submodules(repository: str, commit: str, archive: Path) -> list[tuple[str, str, str]]:
    """What the source's .gitmodules declares, each at the commit this one pins (path, address, commit), asked as the app asks GitHub."""
    with zipfile.ZipFile(archive) as source:
        top = source.namelist()[0].split('/')[0]
        try:
            declared = source.read(top + '/.gitmodules').decode()
        except KeyError:
            return []
    found = []
    for section in re.split(r'(?m)^\[submodule ', declared)[1:]:
        path, address = (re.search(r'(?m)^\s*' + key + r'\s*=\s*(\S+)', section)[1] for key in ('path', 'url'))
        command = ['curl', '-fsSL', '--retry', '5', f'https://api.github.com/repos/{repository}/contents/{path}?ref={commit}']
        if os.environ.get('GH_TOKEN'):
            command += ['-H', 'Authorization: Bearer ' + os.environ['GH_TOKEN']]
        row = json.loads(subprocess.run(command, check=True, capture_output=True).stdout)
        require(row.get('type') == 'submodule' and re.fullmatch('[0-9a-f]{40}', row.get('sha', '')), f'{path} is not a submodule here')
        found.append((path, address.removesuffix('.git').removeprefix('https://github.com/'), row['sha']))
    return found


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--recipe', type=Path, required=True); parser.add_argument('--repository'); parser.add_argument('--commit')
    parser.add_argument('--toolchain', type=Path, required=True, help='the unpacked toolchain kit; its environment is imported as ' + ENVIRONMENT)
    parser.add_argument('--ccache', type=Path, required=True); parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--programs', type=Path, required=True); parser.add_argument('--content', type=Path, required=True)
    parser.add_argument('--logs', type=Path, required=True)
    args = parser.parse_args()
    recipe = server_recipe.Recipe.load(args.recipe)
    repository, commit = args.repository or recipe.repository, args.commit or recipe.commit
    revision = recipe.revision(commit)
    args.work.mkdir(parents=True); args.logs.mkdir(parents=True, exist_ok=True); args.ccache.mkdir(parents=True, exist_ok=True)
    (args.work / 'selection.json').write_text(json.dumps(dict(formatVersion=1, scope=server_recipe.SELECTION_SCOPE, serverRevision=revision,
                                                              recipe=recipe.document)))
    vault = args.work / 'vault'; vault.mkdir()
    download(repository, commit, vault / 'server')
    parts = []
    for number, (path, address, at) in enumerate(submodules(repository, commit, vault / 'server')):
        download(address, at, vault / f'submodule-{number}')
        parts.append((path, at, f'https://github.com/{address}', f'/vault/submodule-{number}'))
    for name, address, at in recipe.modules:
        download(address, at, vault / name)
        parts.append((f'modules/{name}', at, f'https://github.com/{address}', f'/vault/{name}'))
    kit, build = args.work / 'kits/new', args.work / 'work'
    kit.parent.mkdir()
    events = helper({args.work: '/device', vault: '/vault:ro', args.toolchain: '/toolchain:ro'}, '/app/runtime/source_kit.py',
                    '--recipe', '/device/selection.json', '--commit', commit, '--source', f'https://github.com/{repository}=/vault/server',
                    *[value for part in parts for value in ('--part', '='.join(part))], '--toolchain', '/toolchain', '--output', '/device/kits/new')
    subprocess.run(['sudo', 'chown', '-R', f'{os.getuid()}:{os.getgid()}', str(args.work)], check=True)
    print('kit:', json.dumps(events[-1]['result']), flush=True)
    document = json.loads((kit / 'kit.json').read_text())
    shutil.copy(kit / 'kit.json', args.logs / 'kit.json')
    scripts = build / '.azm/bin'; scripts.mkdir(parents=True)
    for script in (ROOT / 'app/src/main/assets/build-kit/guest').iterdir():
        shutil.copy(script, scripts / script.name); os.chmod(scripts / script.name, 0o755)
    seconds = {}
    for step in STEPS:
        began = time.monotonic()
        with (args.logs / f'{step}.log').open('wb') as log:
            code = subprocess.run(['docker', 'run', '--rm', '--network', 'none', '-v', f'{kit}:/kit:ro', '-v', f'{build}:/work', '-v', f'{args.ccache}:/ccache',
                                   '-e', f'AZM_JOBS={os.cpu_count()}', '-e', 'AZM_REQUIRE_SEAL=1', '-e', 'AZM_CCACHE=/ccache', ENVIRONMENT,
                                   'sh', '/work/.azm/bin/azm-build', step], stdout=log, stderr=subprocess.STDOUT).returncode
        seconds[step] = round(time.monotonic() - began)
        print(f'{step}: exit {code}, {seconds[step]} s', flush=True)
        if code:
            text = (args.logs / f'{step}.log').read_text(errors='replace')
            errors = sorted({line[:300] for line in text.splitlines() if ' error: ' in line or 'undefined reference' in line or 'CMake Error' in line})
            print('\n'.join(errors[:60])); print(text[-5000:])
            require(False, f'{step} failed')
    subprocess.run(['sudo', 'chown', '-R', f'{os.getuid()}:{os.getgid()}', str(build), str(args.ccache)], check=True)
    state = build / '.azm/state'
    stats = dict(line.split('\t') for line in (state / 'ccache').read_text().splitlines() if '\t' in line) if (state / 'ccache').is_file() else {}
    # What the app copies when the owner chooses the build (ServerBuild.deploy).
    stage = build / 'stage'
    for name in ('bin/authserver', 'bin/worldserver', 'bin/dbimport', 'etc/authserver.conf.dist', 'etc/worldserver.conf.dist', 'etc/dbimport.conf.dist'):
        (args.programs / name).parent.mkdir(parents=True, exist_ok=True); shutil.copy2(stage / name, args.programs / name)
    if (stage / 'etc/modules').is_dir():
        shutil.copytree(stage / 'etc/modules', args.programs / 'etc/modules')
    (args.programs / 'provenance').mkdir()
    (args.programs / 'provenance/server.json').write_text(json.dumps(dict(formatVersion=1, serverCommit=revision, kitId=document['kitId'])) + '\n')
    args.content.parent.mkdir(parents=True, exist_ok=True)
    helper({args.work: '/device:ro', vault: '/vault:ro', args.content.parent: '/contents'}, '/app/runtime/esteria_server.py', 'content',
           '--recipe', '/device/selection.json', '--commit', commit, '--source', '/vault/server',
           *[value for path, _at, _address, archive in parts for value in ('--part', f'{path}={archive}')], '--output', f'/contents/{args.content.name}')
    # The helper writes as the container's root, for itself alone; the next steps and the workflow's cache are the runner's.
    subprocess.run(['sudo', 'chown', '-R', f'{os.getuid()}:{os.getgid()}', str(args.content)], check=True)
    result = dict(recipe=recipe.id, repository=repository, commit=commit, revision=revision, kitId=document['kitId'][:12], seconds=seconds,
                  sourceFiles=document['source']['entries'], layout=document['source']['layout'], mapFormats=document['source']['mapFormats'],
                  downloads=[row['content'] for row in document['downloads']['provided']], downloadsMissing=document['downloads']['missing'],
                  patchesLeftOut=(state / 'patches.left-out').read_text().splitlines() if (state / 'patches.left-out').is_file() else [],
                  cache={key: int(stats[key]) for key in ('direct_cache_hit', 'preprocessed_cache_hit', 'cache_miss') if key in stats},
                  cacheKiB=int(stats.get('cache_size_kibibyte', 0)), modules=len(list((args.programs / 'etc/modules').glob('*'))) if (args.programs / 'etc/modules').is_dir() else 0)
    (args.logs / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    print('AZM-SOURCE-BUILD', json.dumps(result, sort_keys=True), flush=True)
    subprocess.run(['sudo', 'rm', '-rf', str(args.work)], check=True)


if __name__ == '__main__':
    main()
