#!/usr/bin/env python3
"""A small stand-in for AzerothCore's dbimport, for host tests of the database update path.

It does what the real one does to a database, with the real mysql client: an empty database is filled
from data/sql/base/<db>/*.sql in name order; then every data/sql/updates/<db>/*.sql that the `updates`
table does not name is applied and recorded. A file that fails stops the run with exit code 1, after
whatever its earlier statements did.
"""
import pathlib
import re
import subprocess
import sys

configuration = dict(re.findall(r'^\s*([A-Za-z0-9_.]+)\s*=\s*"?(.*?)"?\s*$', pathlib.Path(sys.argv[2]).read_text(), re.M))
source = pathlib.Path(configuration['SourceDirectory'])


def mysql(info, sql):
    host, port, user, password, name = info.split(';')
    options = pathlib.Path(configuration['TempDir']) / 'client.cnf'
    options.write_text(f'[client]\nuser={user}\npassword={password}\n'); options.chmod(0o600)
    done = subprocess.run([configuration['MySQLExecutable'], f'--defaults-file={options}', '--protocol=TCP', '-h', host, '-P', port,
                           '--batch', '--skip-column-names', name], input=sql.encode(), capture_output=True)
    if done.returncode:
        raise RuntimeError(done.stderr.decode(errors='replace')[:400])
    return done.stdout.decode().splitlines()


assert configuration['Updates.EnableDatabases'] == '7' and configuration['Updates.AutoSetup'] == '1'
for key, name in (('LoginDatabaseInfo', 'db_auth'), ('CharacterDatabaseInfo', 'db_characters'), ('WorldDatabaseInfo', 'db_world')):
    info = configuration[key]
    try:
        if not mysql(info, 'SHOW TABLES;'):
            for file in sorted((source / 'data/sql/base' / name).glob('*.sql')):
                print(f">> Applying '{file.name}'...", flush=True); current = file.name
                mysql(info, file.read_text())
        applied = set(mysql(info, 'SELECT name FROM updates;'))
        for file in sorted((source / 'data/sql/updates' / name).glob('*.sql')):
            if file.name not in applied:
                print(f'>> Applying update "{file.name}"', flush=True); current = file.name
                mysql(info, file.read_text())
                mysql(info, f"INSERT INTO updates (name, hash, state) VALUES ('{file.name}', '', 'RELEASED');")
    except RuntimeError as error:
        print(f"ERROR: Applying of file '{current}' to database '{info.split(';')[-1]}' failed! {error}", flush=True)
        sys.exit(1)
