"""screens.py EVIDENCE-FOLDER: the installed app as its owner uses it, on the offline Android fixture.

Opens every page and screen, sets an Esteria profile up through the app's buttons (prepare, maps, test-start, server load),
ends the world server and then the whole app while they run, and brings a server the app has never seen from its stored source to a
running and stopped build. The system's file pickers are the one thing it leaves out: what they would return goes to the app's
service exactly as the launcher sends it. Every step must leave the app's process alive and Android's crash log empty.

INPUT (mounted read-only at /esteria-qa/input): Data.zip, source.zip (one commit of upstream AzerothCore), toolchain.zip.
"""
from pathlib import Path
from xml.etree import ElementTree
import base64
import io
import re
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'retained_database'))
from android_platform import CONTAINER, PACKAGE, android_tool, shell  # noqa: E402

CODE = 'io.github.russianranger.esteria'
SERVICE, INPUT = f'{PACKAGE}/{CODE}.SessionService', 'file:///esteria-qa/input/'
FILES = f'/data/data/{PACKAGE}/files'
PROFILE = 'Zaphod'  # a name that must not reach a support bundle
found = {}  # what the last support bundle held, by name
began, evidence, shots = time.monotonic(), Path(sys.argv[1]), []


def say(*words):
    print('AZM_SCREEN', int(time.monotonic() - began), *words, flush=True)


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


# ---------------------------------------------------------------- the screen

class Node:
    def __init__(self, element):
        self.text, self.about = element.get('text') or '', element.get('content-desc') or ''
        self.enabled, self.scrolls = element.get('enabled') == 'true', element.get('scrollable') == 'true'
        left, top, right, bottom = map(int, re.findall(r'-?\d+', element.get('bounds')))
        self.box = (left, top, right, bottom)

    def middle(self):
        return (self.box[0] + self.box[2]) // 2, (self.box[1] + self.box[3]) // 2


def nodes(attempts=12):
    """What the screen shows now; a screen that changes all the time is asked again."""
    for attempt in range(attempts):
        try:
            said = android_tool('EXTERNAL_STORAGE=/sdcard', 'uiautomator', 'dump', '/data/local/tmp/screen.xml', timeout=60)
            if 'dumped to' in said:
                tree = ElementTree.fromstring(shell('cat', '/data/local/tmp/screen.xml'))
                return [Node(element) for element in tree.iter('node') if element.get('bounds')]
        except (RuntimeError, subprocess.SubprocessError, ElementTree.ParseError) as busy:
            said = str(busy)
        time.sleep(1.5)
    raise RuntimeError('the screen cannot be read: ' + said[-300:])


def swipe(up, shown):
    """Scrolls the largest list or page on the screen by most of its height; False when nothing scrolls."""
    lists = [node for node in shown if node.scrolls]
    if not lists:
        return False
    left, top, right, bottom = max(lists, key=lambda node: (node.box[2] - node.box[0]) * (node.box[3] - node.box[1])).box
    low, high, x = bottom - (bottom - top) // 6, top + (bottom - top) // 6, str(left + (right - left) // 2)
    android_tool('input', 'swipe', x, str(low if up else high), x, str(high if up else low), '300')
    time.sleep(0.5); return True


def same(first, second):
    return [node.text for node in first] == [node.text for node in second]


def to_the_top(scrolls=30):
    """Up until nothing moves: twice in a row, because a busy screen may miss a swipe."""
    before, still = nodes(), 0
    for _ in range(scrolls):
        if not swipe(False, before):
            return
        after = nodes()
        still = still + 1 if same(before, after) else 0
        if still == 2:
            return
        if still:
            time.sleep(2)
        before = after


def visible(text, exact=False, found=None):
    wanted = text.casefold()
    for node in found if found is not None else nodes():
        shown = node.text.casefold()
        if (shown == wanted if exact else wanted in shown) and node.box[3] - node.box[1] > 4:
            return node
    return None


def see(text, exact=False, scrolls=30, needed=True):
    """The text on this page, wherever it is: from here down, then once more from the top."""
    for go in ('down', 'top'):
        if go == 'top':
            to_the_top(scrolls)
        last, still = None, 0
        for _ in range(scrolls):
            shown = nodes()
            node = visible(text, exact, shown)
            if node:
                return node
            texts = [each.text for each in shown]
            still = still + 1 if texts == last else 0
            if still == 2:
                break
            if still:
                time.sleep(2)
            last = texts
            if not swipe(True, shown):
                break
    if needed:
        raise RuntimeError(f'the page does not show "{text}"; it shows: ' + ' | '.join(filter(None, texts))[:1500])
    return None


def tap(text, exact=False, wait=1.0):
    """Taps what shows this text; "=text" is exactly that text, as a dialog's own button."""
    if text.startswith('='):
        text, exact = text[1:], True
    node = see(text, exact)
    for _ in range(40):  # buttons rest while an operation runs
        if node.enabled:
            break
        time.sleep(1.5); node = see(text, exact)
    require(node.enabled, f'"{text}" stays disabled')
    x, y = node.middle()
    android_tool('input', 'tap', str(x), str(y)); time.sleep(wait)
    return node


def back():
    android_tool('input', 'keyevent', 'KEYCODE_BACK'); time.sleep(1)


def shot(name):
    """The screen as a picture in the evidence, and small in the log."""
    shell('screencap', '-p', '/data/local/tmp/screen.png')
    raw = subprocess.check_output(['docker', 'exec', CONTAINER, 'cat', '/data/local/tmp/screen.png'])
    number = f'{len(shots):02d}-{name}'; shots.append(number)
    (evidence / f'{number}.png').write_bytes(raw)
    try:
        from PIL import Image
        small = io.BytesIO(); Image.open(io.BytesIO(raw)).convert('RGB').resize((960, 540)).save(small, 'JPEG', quality=38)
        text = base64.b64encode(small.getvalue()).decode()
        for part in range(0, len(text), 3000):
            print(f'AZM_SHOT {number} {text[part:part + 3000]}')
    except ImportError:
        pass
    say('picture', number)


# ---------------------------------------------------------------- the app

def alive(pid):
    now = shell('sh', '-c', f'pidof {PACKAGE} || true')
    crashes = shell('sh', '-c', 'logcat -b crash -d -t 200 || true')
    if PACKAGE in crashes or CODE in crashes:
        raise RuntimeError('the app crashed: ' + crashes[-3000:])
    require(now == pid, f'the app\'s process ended ({pid} → {now or "none"})')


def open_app():
    android_tool('am', 'start', '-W', '-n', f'{PACKAGE}/{CODE}.MainActivity'); time.sleep(4)
    pid = shell('pidof', PACKAGE)
    require(re.fullmatch('[0-9]+', pid), 'the app does not run'); return pid


def log_since(moment):
    """The app's own log lines after a moment (epoch ms), of whichever profile is active."""
    lines = shell('sh', '-c', f'cat {FILES}/state/logs/launcher.log 2>/dev/null || true').splitlines()
    return [line for line in lines if re.match(r'\d{13} ', line) and int(line[:13]) >= moment]


def finished(action, moment, minutes):
    deadline = time.monotonic() + minutes * 60
    while time.monotonic() < deadline:
        lines = log_since(moment)
        for line in lines:
            if 'Operation worker finished' in line and f'action={CODE}.{action} ' in line:
                time.sleep(1); return lines
        time.sleep(2)
    raise RuntimeError(f'{action} did not finish in {minutes} minutes: ' + ' | '.join(log_since(moment)[-6:])[:2500])


def now():
    return int(shell('date', '+%s')) * 1000


def send(action, minutes, data=None, **extras):
    """An operation as the launcher sends it once the system's picker has returned a file."""
    command = ['am', 'start-foreground-service', '-n', SERVICE, '-a', f'{CODE}.{action}']
    if data:
        command += ['-d', data]
    for key, value in extras.items():
        command += ['--es', key, value]
    moment = now(); android_tool(*command)
    return finished(action, moment, minutes)


def press(button, action, minutes, *then):
    """A button of the app, and what it starts, to its end; ``then``: the dialogs' own buttons on the way."""
    moment = now(); tap(button)
    for each in then:
        tap(each)
    return finished(action, moment, minutes)


def status(*parts):
    """The launcher's status line says all of this."""
    for _ in range(20):
        found = nodes()
        line = next((node.text for node in found if all(part.casefold() in node.text.casefold() for part in parts)), None)
        if line:
            say('status', line.replace('\n', ' ')[:400]); return line
        if not swipe(True, found):
            break
    raise RuntimeError(f'no status with {parts}; the screen shows: ' + ' | '.join(filter(None, (node.text for node in nodes())))[-1500:])


def page(name):
    """One of the launcher's pages; their buttons are at the top."""
    if not visible(name, exact=True):
        to_the_top()
    tap(name, exact=True)


def processes(pattern):
    return [int(pid) for pid in shell('sh', '-c', f'pgrep -f {pattern} || true').split()]


def world_server():
    """The world server's own processes, not the shell that asks."""
    found = []
    for pid in processes('/bin/worldserver'):
        command = shell('sh', '-c', f'tr "\\\\0" " " < /proc/{pid}/cmdline 2>/dev/null || true')
        if command.split(' ')[0].endswith('/worldserver'):
            found.append(pid)
    return found


# ---------------------------------------------------------------- what an owner does

def every_page(pid):
    for name in ('Play', 'Setup', 'Options', 'Tools'):
        page(name); shot('page-' + name.lower()); alive(pid)
    page('Setup')
    tap('Guide · the whole process'); see('AzeRRothMulti guide'); shot('guide'); alive(pid); back()
    page('Options')
    for button, expected in (('Server recipes', 'From the Ashes'), ('Server sources', 'Get a source from GitHub')):
        tap(button); see(expected); shot(button.replace(' ', '-').lower()); alive(pid); back()
    page('Setup'); tap('Profiles · switch'); tap('Add a profile…'); see('AzerothCore', scrolls=4); shot('add-profile'); back()
    alive(pid)


def esteria(pid):
    send('CREATE_PROFILE', 2, profileName=PROFILE, profileFamily='esteria-custom')
    page('Setup')
    press('Profiles · switch', 'SWITCH_PROFILE', 5, PROFILE, 'Switch to this profile', '=Switch'); alive(pid)
    status('Setting up: ' + PROFILE); shot('esteria-setup')
    for button, expected in (('Backups', 'Back up now'), ('Server settings', 'Done')):
        page('Options'); tap(button); time.sleep(2); see(expected, needed=button == 'Backups'); shot('esteria-' + button.replace(' ', '-').lower()); back(); alive(pid)
    page('Setup')
    lines = press('Prepare / fully verify', 'PREPARE_WORLD', 90); alive(pid)
    status('server prepared'); say('prepared', *[line[14:200] for line in lines if 'Server database ready' in line])
    send('ESTERIA_MAPS', 60, data=INPUT + 'Data.zip', mapSource='archive'); alive(pid); status('Test maps installed')
    test_start(pid, 'started and listened'); shot('esteria-tested')

    # The load: by the device's memory, then the owner's choice, which the next start's log confirms.
    page('Options'); node = see('Server load · Automatic'); say('load', node.text); shot('options-server')
    press('Server load ·', 'SERVER_LOAD', 1, 'Light ·'); see('Server load · Light')
    page('Options'); press('Server load ·', 'SERVER_LOAD', 1, 'Automatic ·'); first = see('Server load · Automatic').text; alive(pid)

    # Android ends the world server, then the whole app, as it does when memory runs short.
    moment = now(); page('Play'); tap('Test-start the servers')
    servers = wait_for_world_server()
    for each in servers:
        shell('kill', '-9', str(each))
    finished('ESTERIA_SERVER_TEST', moment, 10); alive(pid)
    # Esteria's computer players are off, so there is nothing a lighter load would turn down, and the app says so.
    status('Android ended the server', 'no computer players'); shot('server-ended')
    page('Options'); after = see('Server load · Automatic').text; say('load', first, '→', after)
    require(after == first, 'the load went down without anything to turn down')

    page('Play'); tap('Test-start the servers'); wait_for_world_server()
    shell('kill', '-9', pid); say('the app was ended')
    # Android ends what an app leaves behind with it; a container without its process groups may not.
    for _ in range(20):
        left = processes('esteria_server.py') + processes('/usr/sbin/mysqld')
        if not left:
            break
        time.sleep(1)
    if left:
        say('left behind', len(left), 'processes; ended here')
        for each in left + world_server() + processes('/bin/authserver') + processes('libproot'):
            shell('sh', '-c', f'kill -9 {each} 2>/dev/null || true')
        time.sleep(2)
    pid = open_app(); page('Play'); status('interrupted' if not visible('memory ran short') else 'memory ran short')
    shot('after-the-end'); test_start(pid, 'started and listened')
    return pid


def wait_for_world_server():
    deadline = time.monotonic() + 900
    while time.monotonic() < deadline:
        # A test-start stops its servers as soon as they are ready, which a warm start is within 20 seconds.
        if world_server():
            time.sleep(3); return world_server()
        time.sleep(0.5)
    raise RuntimeError('the world server did not start')


def test_start(pid, *expected):
    page('Play')
    lines = press('Test-start the servers', 'ESTERIA_SERVER_TEST', 60); alive(pid)
    status(*expected); say('servers', *[line[14:200] for line in lines if 'Servers ready' in line])


def never_seen(pid):
    """Any AzerothCore server: its source from the vault, the build tools, the version to build, a build begun and stopped."""
    send('CREATE_PROFILE', 2, profileName='Marvin', profileFamily='azerothcore')
    page('Setup'); press('Profiles · switch', 'SWITCH_PROFILE', 5, 'Marvin', 'Switch to this profile', '=Switch'); alive(pid)
    see('Server · bundled or other', scrolls=6); shot('new-server-setup')
    send('SOURCE_IMPORT', 20, data=INPUT + 'source.zip')
    send('BUILD_KIT_IMPORT', 20, data=INPUT + 'toolchain.zip'); alive(pid)
    page('Options'); tap('Server sources'); shot('sources')
    press('Use this source for Marvin', 'CHOOSE_SOURCE', 5); alive(pid); see('comes from an archive you imported'); shot('source-chosen'); back()
    page('Setup'); tap('Build the server on this device'); see('Version to build', scrolls=6); shot('build-page')
    see('Build tools: imported'); alive(pid)
    moment = now(); tap('Build the server on this device', exact=True, wait=3); shot('build-check')
    tap('=Start the build', wait=2); say('build started')
    # The page changes all the time while it builds, which its reader cannot follow: a picture, then what the page's Stop button sends.
    time.sleep(300); alive(pid); shot('building')
    android_tool('am', 'startservice', '-n', SERVICE, '-a', CODE + '.CANCEL')
    finished('BUILD_SERVER', moment, 10); alive(pid); see('You stopped the build'); shot('build-stopped')
    moment = now(); tap('=Resume the build', wait=3); shot('resume-check'); tap('=Resume the build'); say('build resumed')
    lines = finished('BUILD_SERVER', moment, 90); alive(pid)
    see('This profile runs the server built on this device'); shot('built'); back()
    say('built', *[line[14:300] for line in lines if 'built on this device' in line])

    page('Setup'); press('Prepare / fully verify', 'PREPARE_WORLD', 60); alive(pid); status('server prepared')
    send('ESTERIA_MAPS', 60, data=INPUT + 'Data.zip', mapSource='archive'); alive(pid); status('Test maps installed')
    test_start(pid, 'started and listened'); page('Setup'); shot('new-server-ready')


def support_bundle(pid):
    # Through the system's own picker, which names the file and puts it with the downloads.
    moment = now(); page('Tools'); tap('Export support bundle', wait=5); shot('picker'); tap('=Save')
    finished('EXPORT', moment, 5); alive(pid)
    target = shell('sh', '-c', 'ls -t /data/media/0/Download/*.zip | head -1')
    raw = subprocess.check_output(['docker', 'exec', CONTAINER, 'cat', target])
    import zipfile
    with zipfile.ZipFile(io.BytesIO(raw)) as bundle:
        texts = {name: bundle.read(name).decode('utf-8', 'replace') for name in bundle.namelist()}
    say('support bundle', len(raw), 'bytes', len(texts), 'files')
    require(any('server.load' in text for text in texts.values()), 'the bundle does not say the server load')
    for name, text in texts.items():
        require(PROFILE not in text and 'Marvin' not in text, f'{name} holds a profile name')
    found.clear(); found.update(texts)


def run(name, *steps):
    """Opens the app and takes every step with its process, which a step may replace by another; what shows when one fails."""
    evidence.mkdir(parents=True, exist_ok=True)
    shell('pm', 'grant', PACKAGE, 'android.permission.POST_NOTIFICATIONS')
    shell('sh', '-c', f'appops set --uid {PACKAGE} MANAGE_EXTERNAL_STORAGE allow || true')
    android_tool('input', 'keyevent', 'KEYCODE_WAKEUP'); shell('wm', 'dismiss-keyguard')
    for scale in ('window_animation_scale', 'transition_animation_scale', 'animator_duration_scale'):
        shell('settings', 'put', 'global', scale, '0')
    shell('settings', 'put', 'system', 'screen_off_timeout', '86400000')
    pid = open_app(); say('app started')
    try:
        for step in steps:
            pid = step(pid) or pid
            alive(pid)
    except BaseException as failed:
        say('FAILED', str(failed)[:3000].replace('\n', ' | '))
        for wanted in (lambda: shot('failed'), lambda: say('log', ' || '.join(line[14:400] for line in log_since(0)[-25:])),
                       lambda: say('crash', shell('sh', '-c', 'logcat -b crash -d -t 80 || true')[-3000:].replace('\n', ' | '))):
            try:
                wanted()
            except Exception as also:  # noqa: BLE001 - the first failure is the one to report
                say('also', also)
        raise SystemExit(1)
    print(f'AZM_RESULT {name} success', flush=True)


if __name__ == '__main__':
    run('screens', every_page, esteria, never_seen, support_bundle)
