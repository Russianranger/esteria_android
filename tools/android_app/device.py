"""device.py EVIDENCE CLASS ARGUMENTS...: run one of this folder's tests as the installed app on the offline Android fixture."""
from pathlib import Path
import re
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'retained_database'))
from android_platform import CONTAINER, PACKAGE, platform_environment, shell  # noqa: E402

evidence_path, observer, arguments = Path(sys.argv[1]), sys.argv[2], sys.argv[3:]
assert re.fullmatch('[A-Za-z]{1,40}OnAndroid', observer)
uid = shell('stat', '-c', '%u', '/data/user/0/' + PACKAGE)
assert uid.isdecimal() and 10000 <= int(uid) < 100000
apk = shell('pm', 'path', PACKAGE).removeprefix('package:')
assert re.fullmatch(r'/data/app/[A-Za-z0-9_./=+~-]+/base\.apk', apk)
command = ['docker', 'exec', '--user', f'{uid}:{uid}', CONTAINER, '/system/bin/env', '-i', *platform_environment(),
           'CLASSPATH=/esteria-qa/input/observer.jar:' + apk, '/system/bin/app_process64',
           '-Djava.library.path=' + apk.rsplit('/', 1)[0] + '/lib/arm64:/system/lib64', '/system/bin',
           'io.github.russianranger.esteria.runtime.' + observer, *arguments]
with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors='replace') as process, evidence_path.open('w') as evidence:
    passed = False
    for line in process.stdout:
        if line.startswith('AZM_'):
            print(line[:3500].rstrip(), flush=True); evidence.write(line)
            passed = passed or re.fullmatch('AZM_RESULT [a-z-]+ success', line.strip()) is not None
        else:
            evidence.write('  ' + line)
if process.returncode or not passed:
    raise SystemExit(f'{observer} did not pass on Android (exit {process.returncode})')
