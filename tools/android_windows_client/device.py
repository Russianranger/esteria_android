"""Run the Windows client observer in the installed package's environment and UID on the offline Android fixture."""
from pathlib import Path
import re
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'retained_database'))
from android_platform import CONTAINER, PACKAGE, platform_environment, shell  # noqa: E402

uid = shell('stat', '-c', '%u', '/data/user/0/' + PACKAGE)
assert uid.isdecimal() and 10000 <= int(uid) < 100000
apk = shell('pm', 'path', PACKAGE).removeprefix('package:')
assert re.fullmatch(r'/data/app/[A-Za-z0-9_./=+~-]+/base\.apk', apk)
command = ['docker', 'exec', '--user', f'{uid}:{uid}', CONTAINER, '/system/bin/env', '-i', *platform_environment(),
           'CLASSPATH=/esteria-qa/input/observer.jar:' + apk, '/system/bin/app_process64',
           '-Djava.library.path=' + apk.rsplit('/', 1)[0] + '/lib/arm64:/system/lib64', '/system/bin',
           'io.github.russianranger.esteria.runtime.WindowsClientOnAndroid', '/esteria-qa/input/standin', *sys.argv[2:]]
with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as process, Path(sys.argv[1]).open('w') as evidence:
    passed = False
    for line in process.stdout:
        if line.startswith('AZM_'):
            print(line[:1500].rstrip(), flush=True); evidence.write(line)
            passed = passed or line.strip() == 'AZM_RESULT windows-client success'
        else:
            evidence.write('  ' + line)
if process.returncode or not passed:
    raise SystemExit(f'the Windows client did not pass on Android (exit {process.returncode})')
