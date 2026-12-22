"""play.py EVIDENCE-FOLDER: an evening with a server's own Windows client, through the app's buttons, on the offline Android fixture.

A From the Ashes profile, its server built and set up before (RecipeServerOnAndroid.java puts the finished build, its database and
its world data into the profile this makes), and a client folder on the device's storage whose Wow.exe is the stand-in
(runtime/windows-client-probe/standin.c). Then what an owner does: link the folder, allow its program, prepare, start. This
machine has no graphics chip, so the first start ends as one does that cannot draw, and the app must say so; the next ones draw
with the runtime's software driver: skip the film, log in, stop; start again, and the client crashes; the support bundle, which
must say why and name nobody.

INPUT (mounted read-only at /esteria-qa/input): source.zip, programs, data (From the Ashes), standin, the Wine runtime's archive,
observer.jar with RecipeServerOnAndroid, robot.
"""
from pathlib import Path
import json
import re
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import screens as app  # noqa: E402
from screens import CODE, FILES, PACKAGE, alive, android_tool, back, finished, nodes, now, page, press, require, say, see, send, shell, shot, status, tap  # noqa: E402

FOLDER = 'World of Warcraft 3.3.5a (Ashes)'  # no name of a folder may reach a support bundle either
GAME = FILES + '/state/client-work/windows-client'


def read(path):
    return shell('cat', path)


def profile(pid):
    send('CREATE_PROFILE', 2, profileName=app.PROFILE, profileFamily='fta')
    page('Setup'); press('Profiles · switch', 'SWITCH_PROFILE', 5, app.PROFILE, 'Switch to this profile', '=Switch'); alive(pid)
    status('Setting up: ' + app.PROFILE); shot('profile')
    # The build itself is other tests' subject: its result goes into this profile while the app is closed.
    android_tool('am', 'force-stop', PACKAGE)
    subprocess.run([sys.executable, str(Path(__file__).with_name('device.py')), str(app.evidence / 'server.txt'), 'RecipeServerOnAndroid', 'fta',
                    '/esteria-qa/input', 'ready'], check=True)
    pid = app.open_app(); page('Setup'); see('Uses the server built on this device'); shot('server-ready'); return pid


def client(pid):
    shell('sh', '-c', f'mkdir -p "/data/media/0/Games" && cp -r /esteria-qa/input/standin "/data/media/0/Games/{FOLDER}" && chown -R media_rw:media_rw /data/media/0/Games')
    place = f'primary:Games/{FOLDER}'.replace(':', '%3A').replace('/', '%2F').replace(' ', '%20').replace('(', '%28').replace(')', '%29')
    send('LINK_CLIENT', 5, data='content://com.android.externalstorage.documents/tree/' + place); alive(pid)
    page('Setup'); see('Plays with · the folder\'s own Windows client'); see('Check and allow that program below'); shot('client-linked')
    moment = now(); tap("Check and allow the folder's client program", wait=4); shot('client-question'); tap('=Allow it')
    finished('ALLOW_CLIENT', moment, 2); alive(pid); see('plays with its own Wow.exe')
    began = time.monotonic(); lines = press('Prepare / fully verify', 'PREPARE_WORLD', 60); alive(pid)
    status('server prepared', 'you log in yourself'); see('Ready to play'); shot('ready')
    say('prepared in', int(time.monotonic() - began), 's;', *[line[14:200] for line in lines if 'Windows client prepared' in line])


def gear():
    """The game's settings, by the gear over its picture."""
    for _ in range(20):
        found = next((node for node in nodes() if node.about.startswith('Advanced game settings')), None)
        if found:
            x, y = found.middle(); android_tool('input', 'tap', str(x), str(y)); time.sleep(1.5)
            if app.visible('Session details'):
                return
        time.sleep(2)
    raise RuntimeError('the gear does not open: ' + ' | '.join(filter(None, (node.text for node in nodes())))[:800])


def start(pid):
    """Start local game, until the client's picture has the screen; the moment it was asked for."""
    page('Play'); moment = now(); began = time.monotonic(); tap('Start local game')
    while time.monotonic() - began < 900:
        alive(pid)
        lines = app.log_since(moment)
        require(not any('Operation worker finished' in line for line in lines), 'the game ended at once: ' + ' | '.join(lines[-8:])[:2000])
        shown = nodes()
        if app.visible('Viewing full screen', found=shown):
            tap('Got it')  # Android's own question, once
        elif any(node.about.startswith('Advanced game settings') for node in shown):
            say('the game has the screen after', int(time.monotonic() - began), 's')
            time.sleep(12); return moment
        time.sleep(2)
    raise RuntimeError('the game never had the screen')


def ended(moment, pid):
    lines = finished('START', moment, 6); alive(pid); time.sleep(3)
    closed = next((line[14:] for line in lines if 'Game owner closed' in line), 'nothing')
    say('session', closed); return lines, closed


def no_graphics(pid):
    page('Play'); moment = now(); tap('Start local game')
    ended(moment, pid)
    status("The server's own client ended early: it ended by itself after", '(exit code 3)', 'saved and stopped normally'); shot('no-graphics')
    shell('sh', '-c', f'touch {FILES}/state/qa-software-graphics')


def evening(pid):
    account = json.loads(read(f'{FILES}/state/server-work/state/accounts/local-player.json'))
    moment = start(pid); shot('game')
    gear(); shot('game-settings'); tap('Skip film', wait=3); alive(pid)
    gear(); tap('Log in', wait=6); shot('logged-in'); alive(pid)
    gear(); tap('=Stop session')
    lines, closed = ended(moment, pid)
    require('clientExitAcknowledged=true' in closed and 'recoveryRequired=false' in closed and 'forced=false' in closed, 'the session did not end well: ' + closed)
    status('Local session stopped'); shot('stopped')
    seen = json.loads(read(f'{GAME}/state/Logs/standin.json'))
    say('the client saw', {key: value for key, value in seen.items() if key not in ('typed', 'account')})
    require(seen['typed'] == account['password'].lower() and seen['account'] == account['username'], 'the login was not typed as it should')
    require(seen['archive'] and seen['language'] and seen['library'] and seen['realm'] == '127.0.0.1', 'the client missed something')
    settings = read(f'{GAME}/state/WTF/Config.wtf')
    realm = re.search('SET realmName "([^"]+)"', settings); require(realm, 'the client does not know its realm'); say('realm', realm[1])
    require('realmlist play.example.org' in read(f'/data/media/0/Games/{FOLDER}/Data/enUS/realmlist.wtf'), "the player's folder was changed")


def crash(pid):
    moment = start(pid)
    # What a keyboard sends; the stand-in takes this word for a reason to crash.
    android_tool('input', 'text', 'crash'); time.sleep(1); shot('before-the-crash'); android_tool('input', 'keyevent', 'KEYCODE_ENTER')
    lines, closed = ended(moment, pid)
    status('it crashed (ERROR #132', 'ILLEGAL_INSTRUCTION', "client's own report is in the support bundle"); shot('crashed')
    require('forced=false' in closed and any('Windows client: it crashed' in line for line in lines), 'the crash is not in the log')


def bundle(pid):
    app.support_bundle(pid)
    report = next((text for name, text in app.found.items() if name.endswith('game.windowsClient.report.log')), '')
    say('report', report[:700].replace('\n', ' | '))
    require('ILLEGAL_INSTRUCTION' in report and '== direct3d' in report, 'the crash is not in the support bundle')
    require(any(name.endswith('game.windowsClient.d3d9.log') and 'DXVK' in text for name, text in app.found.items()), "Direct3D's log is not in the support bundle")
    account = json.loads(read(f'{FILES}/state/server-work/state/accounts/local-player.json'))
    for name, text in app.found.items():
        for word in (account['username'], account['password'], FOLDER, 'Games/', 'Hiddenname', 'Somebody', 'Robotest'):
            require(word.lower() not in text.lower(), f'{name} holds what it must not')


if __name__ == '__main__':
    app.run('play', profile, client, no_graphics, evening, crash, bundle)
