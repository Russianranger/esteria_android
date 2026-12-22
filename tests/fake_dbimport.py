#!/usr/bin/env python3
"""A small stand-in for AzerothCore's dbimport, for host tests of the database update path.

It does what the real one does to a database, with the real mysql client: an empty database is filled
from data/sql/base/<db>/*.sql in name order; then every update that the `updates` table does not name is
applied and recorded, the core's own (data/sql/updates/<db>) before the modules' (modules/*/data/sql/<db>),
each in name order. A file that fails leaves what its earlier statements did. Without --dry-run it stops
the run with exit code 1; with it the run records the file as applied all the same, goes on, and ends 1.
"""
import pathlib
import re
import subprocess
import sys

carry_on = '--dry-run' in sys.argv
configuration = dict(re.findall(r'^\s*([A-Za-z0-9_.]+)\s*=\s*"?(.*?)"?\s*$', pathlib.Path(sys.argv[sys.argv.index('--config') + 1]).read_text(), re.M))
source = pathlib.Path(configuration['SourceDirectory'])
failed = 0


def mysql(info, sql):
    host, port, user, password, name = info.split(';')
    options = pathlib.Path(configuration['TempDir']) / 'client.cnf'
    options.write_text(f'[client]\nuser={user}\npassword={password}\n'); options.chmod(0o600)
    done = subprocess.run([configuration['MySQLExecutable'], f'--defaults-file={options}', '--protocol=TCP', '-h', host, '-P', port,
                           '--batch', '--skip-column-names', name], input=sql.encode(), capture_output=True)
    if done.returncode:
        raise RuntimeError(done.stderr.decode(errors='replace')[:400])
    return done.stdout.decode().splitlines()


def apply(info, file):
    global failed
    try:
        mysql(info, file.read_text())
    except RuntimeError as error:
        # The client's own words come first, unterminated by anything of the updater's.
        print(f"{error}", end='', flush=True)
        print(f"Applying of file '{file}' to database '{info.split(';')[-1]}' failed! If you are a user, please pull the latest revision.", flush=True)
        failed += 1
        if not carry_on:
            sys.exit(1)


assert configuration['Updates.EnableDatabases'] == '7' and configuration['Updates.AutoSetup'] == '1'
for key, name in (('LoginDatabaseInfo', 'db_auth'), ('CharacterDatabaseInfo', 'db_characters'), ('WorldDatabaseInfo', 'db_world')):
    info = configuration[key]
    if not mysql(info, 'SHOW TABLES;'):
        for file in sorted((source / 'data/sql/base' / name).glob('*.sql')):
            print(f">> Applying '{file.name}'...", flush=True); apply(info, file)
    applied = set(mysql(info, 'SELECT name FROM updates;'))
    by_name = lambda file: file.name  # noqa: E731
    updates = [*sorted((source / 'data/sql/updates' / name).glob('*.sql'), key=by_name),
               *sorted(source.glob(f"modules/*/data/sql/{name.replace('_', '-')}/**/*.sql"), key=by_name)]
    for file in updates:
        if file.name not in applied:
            print(f'>> Applying update "{file.name}"', flush=True); apply(info, file)
            mysql(info, f"INSERT INTO updates (name, hash, state) VALUES ('{file.name}', '', 'RELEASED');")
sys.exit(1 if failed else 0)
