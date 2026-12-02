"""Host checks for tools/esteria_controller_addons.py and the Esteria controller setup AddOn."""
import io
import json
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import esteria_controller_addons as addons  # noqa: E402

SETUP = addons.ROOT / 'profiles/esteria/addons/_EsteriaControllerSetup'
ROUTER = addons.ROOT / 'core/src/main/java/io/github/russianranger/esteria/core/input/GameInputRouter.java'


def release_zip(entries):
    data = io.BytesIO()
    with zipfile.ZipFile(data, 'w', zipfile.ZIP_DEFLATED) as archive:
        for name, content in entries:
            if content is None:
                archive.writestr(zipfile.ZipInfo(name + '/'), b'')
            else:
                archive.writestr(name, content)
    return data.getvalue()


class ControllerAddOnsTest(unittest.TestCase):
    def setUp(self):
        self.temp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.temp)

    def synthetic(self, entries, case='case', **changes):
        """A lock pinning a synthetic release, and a root that holds the real setup AddOn."""
        base = self.temp / case
        base.mkdir()
        data = release_zip(entries)
        files = [content for _, content in entries if content is not None]
        raw, lock = addons.load_lock()
        pin = dict(lock['consolePort'], bytes=len(data), sha256=addons.sha256(data), files=len(files),
                   fileBytes=sum(len(content) for content in files), folders=['ConsolePort', 'ConsolePortBar'])
        pin.update(changes)
        root = base / 'root'
        shutil.copytree(SETUP, root / lock['setup']['source'])
        lock_path = base / 'lock.json'
        lock_path.write_bytes(addons.encoded(dict(lock, consolePort=pin)))
        source = base / 'release.zip'
        source.write_bytes(data)
        return source, root, lock_path

    GOOD = [('ConsolePort', None), ('ConsolePort/ConsolePort.toc', b'## Interface: 30300\r\nInit.lua\r\n'),
            ('ConsolePort/LICENSE.md', b'The Artistic License 2.0\r\n'), ('ConsolePort/Init.lua', b'-- init\r\n'),
            ('ConsolePortBar', None), ('ConsolePortBar/ConsolePortBar.toc', b'## Interface: 30300\r\n'),
            ('ConsolePortBar/Textures/Swipe - Copy.blp', bytes(range(256)))]

    def test_the_lock_pins_one_release_asset_and_the_setup_loads_first(self):
        raw, lock = addons.load_lock()
        pin = lock['consolePort']
        self.assertEqual(pin['url'], 'https://github.com/leoaviana/ConsolePortLK/releases/download/1.5.0-rc2/ConsolePortLK-1.5.0-rc2.zip')
        self.assertEqual(pin['sha256'], '9ee20bb1f3c5c5b8d45fcc5980a07bb90d49a707e120613453177c05fea6497f')
        self.assertEqual(pin['commit'], '994793729ca4a5b97e87df7ce6b986ec2a370d55')
        self.assertLess(lock['setup']['folder'].lower(), min(folder.lower() for folder in pin['folders']))
        self.assertEqual(raw, addons.encoded(lock))

    def test_a_build_packages_the_release_unmodified_with_the_setup_and_notice(self):
        source, root, lock_path = self.synthetic(self.GOOD)
        first, second = self.temp / 'first', self.temp / 'second'
        result = addons.build(first, source, root, lock_path)
        addons.build(second, source, root, lock_path)
        self.assertEqual((first / addons.ARCHIVE).read_bytes(), (second / addons.ARCHIVE).read_bytes(), 'the bundle is reproducible')
        descriptor = json.loads((first / addons.DESCRIPTOR).read_bytes())
        self.assertEqual(descriptor['folders'], ['ConsolePort', 'ConsolePortBar', '_EsteriaControllerSetup'])
        self.assertEqual(descriptor['guestMount'], '/esteria-addons')
        self.assertEqual(descriptor['lockSha256'], addons.sha256(lock_path.read_bytes()))
        self.assertEqual(result['archive'], descriptor['archive'])
        with tarfile.open(first / addons.ARCHIVE) as archive:
            members = archive.getmembers()
            names = [member.name for member in members]
            self.assertEqual(len(members), descriptor['entries'])
            self.assertEqual(sum(member.size for member in members if member.isfile()), descriptor['fileBytes'])
            for name, content in self.GOOD:
                if content is not None:
                    self.assertEqual(archive.extractfile(name).read(), content, 'byte for byte: ' + name)
            notice = archive.extractfile('NOTICE.txt').read().decode()
            setup = archive.extractfile('_EsteriaControllerSetup/Setup.lua').read()
            self.assertTrue(all(member.uid == 0 and member.mtime == 0 and not member.issym() and not member.islnk() for member in members))
        self.assertEqual(setup, (SETUP / 'Setup.lua').read_bytes())
        self.assertIn('Artistic License 2.0', notice)
        self.assertIn('GPL-3.0-only', notice)
        # Every directory comes before what it holds, as the app's installer expects.
        for index, name in enumerate(names):
            parent = name.rsplit('/', 1)[0] if '/' in name else None
            if parent is not None:
                self.assertIn(parent, names[:index])
        self.assertEqual(set(descriptor['requiredFiles']), {'NOTICE.txt', 'ConsolePort/LICENSE.md', 'ConsolePort/ConsolePort.toc',
                                                            '_EsteriaControllerSetup/Setup.lua', '_EsteriaControllerSetup/_EsteriaControllerSetup.toc'})
        manifest = addons.java_manifest(first).splitlines()
        self.assertTrue(manifest[0].startswith('P\testeria-controller-addons\t' + addons.sha256((first / addons.DESCRIPTOR).read_bytes())))
        self.assertEqual(len(manifest), 6)

    def test_an_asset_that_differs_from_its_pin_is_refused(self):
        source, root, lock_path = self.synthetic(self.GOOD)
        changed = bytearray(source.read_bytes())
        changed[10] ^= 0xff
        source.write_bytes(bytes(changed))
        with self.assertRaisesRegex(ValueError, 'controller-addons-asset-differs-from-pin'):
            addons.build(self.temp / 'out', source, root, lock_path)

    def test_unsafe_or_unexpected_release_contents_are_refused(self):
        cases = {
            'controller-addons-path-component': self.GOOD + [('ConsolePort/../escape.lua', b'x')],
            'controller-addons-zip-top-level': self.GOOD + [('Other/Other.toc', b'x')],
            'controller-addons-zip-duplicate': self.GOOD + [('ConsolePort/init.lua', b'x')],
            'controller-addons-zip-missing-toc': [entry for entry in self.GOOD if entry[0] != 'ConsolePortBar/ConsolePortBar.toc'],
            'controller-addons-zip-missing-license': [entry for entry in self.GOOD if entry[0] != 'ConsolePort/LICENSE.md'],
        }
        for index, (code, entries) in enumerate(cases.items()):
            with self.subTest(code=code):
                source, root, lock_path = self.synthetic(entries, case='case%d' % index)
                with self.assertRaisesRegex(ValueError, code):
                    addons.build(self.temp / ('out-' + code), source, root, lock_path)
        source, root, lock_path = self.synthetic(self.GOOD, case='inventory', files=1)
        with self.assertRaisesRegex(ValueError, 'controller-addons-zip-inventory-differs-from-lock'):
            addons.build(self.temp / 'out-inventory', source, root, lock_path)

    def test_a_symbolic_link_in_the_release_is_refused(self):
        data = io.BytesIO()
        with zipfile.ZipFile(data, 'w') as archive:
            for name, content in self.GOOD:
                archive.writestr(zipfile.ZipInfo(name + '/') if content is None else name, b'' if content is None else content)
            link = zipfile.ZipInfo('ConsolePort/link.lua')
            link.external_attr = (0o120777 << 16)
            archive.writestr(link, b'/etc/passwd')
        raw, lock = addons.load_lock()
        with self.assertRaisesRegex(ValueError, 'controller-addons-zip-link-or-encrypted'):
            addons.zip_members(data.getvalue(), dict(lock, consolePort=dict(lock['consolePort'], folders=['ConsolePort', 'ConsolePortBar'])))

    def test_the_setup_calibration_is_the_router_layout(self):
        lua = (SETUP / 'Setup.lua').read_text()
        block = re.search(r'local KEYS = \{(.*?)\n\}', lua, re.S).group(1)
        setup = dict(re.findall(r'(CP_[A-Z0-9_]+) = \'(F[0-9]+)\'', block))
        router = re.search(r'CONSOLEPORT_CALIBRATION =\s*((?:"[^"]*"\s*\+?\s*)+);', ROUTER.read_text()).group(1)
        text = ''.join(re.findall(r'"([^"]*)"', router))
        self.assertEqual(setup, dict(pair.split('=') for pair in text.split()))
        self.assertEqual(len(setup), 12)
        self.assertIn('## Interface: 30300', (SETUP / '_EsteriaControllerSetup.toc').read_text())

    def test_the_setup_configures_consoleport_once_before_it_reads_its_settings(self):
        interpreter = next((shutil.which(name) for name in ('lua5.1', 'luajit', 'lua', 'texlua') if shutil.which(name)), None)
        if interpreter is None:
            self.skipTest('no Lua interpreter on this host')
        harness = self.temp / 'harness.lua'
        harness.write_text(HARNESS)
        completed = subprocess.run([interpreter, str(harness), str(SETUP / 'Setup.lua')], capture_output=True, text=True, timeout=60)
        self.assertEqual(completed.returncode, 0, completed.stdout + completed.stderr)
        self.assertIn('harness passed', completed.stdout)


# ConsolePort's Xbox preset (shape as in ConsolePortLK 1.5.0-rc2 Controllers/XBOX/Xbox.lua), and the
# client's order: the setup AddOn loads first, then ConsolePort fires ADDON_LOADED to frames in the
# order they registered.
HARNESS = r'''
local setup = arg[1]
local frames, loaded, printed = {}, {}, {}
IsAddOnLoaded = function(name) return loaded[name] == true end
CreateFrame = function()
  local frame = {scripts = {}, events = {}}
  function frame:RegisterEvent(e) self.events[e] = true; table.insert(frames, self) end
  function frame:UnregisterEvent(e) self.events[e] = nil end
  function frame:SetScript(name, fn) self.scripts[name] = fn end
  return frame
end
SlashCmdList = {}
print = function(text) table.insert(printed, text) end
local buttons = {'CP_R_UP','CP_R_DOWN','CP_R_LEFT','CP_R_RIGHT','CP_T1','CP_T2','CP_L_UP','CP_L_DOWN','CP_L_LEFT','CP_L_RIGHT',
  'CP_X_LEFT','CP_X_CENTER','CP_X_RIGHT','CP_T3','CP_T4','CP_T5','CP_T6','CP_T_R3','CP_T_L3'}
local db = {Controllers = {XBOX = {Settings = {CP_M1 = 'CP_TL2', CP_M2 = 'CP_TR2', CP_T1 = 'CP_TL1', CP_T2 = 'CP_TR1',
  CP_T3 = 'CP_L_GRIP1', CP_T4 = 'CP_R_GRIP1', CP_T5 = 'CP_L_GRIP2', CP_T6 = 'CP_R_GRIP2', skipGuideBtn = false}, Bindings = {}}}}
for _, button in ipairs(buttons) do db.Controllers.XBOX.Bindings[button] = {[''] = button == 'CP_R_DOWN' and 'JUMP' or nil} end
ConsolePort = {}
function ConsolePort:GetData(...) assert(select('#', ...) == 0) return db end
function ConsolePort:GetDefaultAddonSettings() return {type = 'PS4', CP_M1 = 'CP_TL1', CP_M2 = 'CP_TL2', autoSellJunk = true} end
local function fire(name)
  for _, frame in ipairs(frames) do
    if frame.events.ADDON_LOADED then frame.scripts.OnEvent(frame, 'ADDON_LOADED', name) end
  end
end
local function start() frames, loaded = {}, {}; assert(loadfile(setup))('_EsteriaControllerSetup', {}); fire('_EsteriaControllerSetup') end
start()
assert(ConsolePortSettings == nil, 'nothing before ConsolePort loads')
loaded.ConsolePort = true; fire('ConsolePort')
local s = ConsolePortSettings
assert(s.type == 'XBOX' and s.CP_M1 == 'CP_TL2' and s.CP_M2 == 'CP_TR2' and s.CP_T1 == 'CP_TL1' and s.CP_T2 == 'CP_TR1', 'Xbox triggers')
assert(s.autoSellJunk == true and s.esteriaControllerSetup == 1, 'defaults kept, marker set')
assert(s.calibration.CP_R_DOWN == 'F11' and s.calibration.CP_L_UP == 'F1' and s.calibration.CP_X_CENTER == nil, 'calibration')
assert(s.skipGuideBtn == true and s.skipCP_T3 and s.skipCP_T6 and s.stickRadialType == 2 and s.stickRadialLocal == false, 'skips and stick')
for button in pairs(db.Controllers.XBOX.Bindings) do
  local skipped = (button == 'CP_X_CENTER' and s.skipGuideBtn) or (button:match('^CP_T[3-6]$') and s['skip' .. button]) or button:match('CP_T_.3')
  assert(skipped or s.calibration[button], 'no calibration for ' .. button)
end
assert(ConsolePortBindingSet.CP_R_DOWN[''] == 'JUMP' and type(next(ConsolePortBindingSet)) == 'string', 'Xbox default bindings, flat')
s.type, s.calibration.CP_R_DOWN = 'PS4', 'SPACE'
local kept, keptBindings = ConsolePortSettings, ConsolePortBindingSet
start(); loaded.ConsolePort = true; fire('ConsolePort')
assert(ConsolePortSettings == kept and kept.type == 'PS4' and kept.calibration.CP_R_DOWN == 'SPACE' and ConsolePortBindingSet == keptBindings, 'own changes kept')
SlashCmdList.ESTERIACONTROLLER('')
start(); loaded.ConsolePort = true; fire('ConsolePort')
assert(kept.type == 'XBOX' and kept.calibration.CP_R_DOWN == 'F11', '/esteriacontroller applies it again')
ConsolePortSettings, ConsolePortBindingSet, printed = {type = 'PS4'}, nil, {}
frames, loaded = {}, {ConsolePort = true}
assert(loadfile(setup))('_EsteriaControllerSetup', {})
assert(ConsolePortSettings.type == 'XBOX' and #printed == 1, 'ConsolePort loaded first: set up for the next reload')
io.write('harness passed\n')
'''


if __name__ == '__main__':
    unittest.main()
