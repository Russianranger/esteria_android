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
                                                            '_EsteriaControllerSetup/Setup.lua', '_EsteriaControllerSetup/HeroAdvancement.lua',
                                                            '_EsteriaControllerSetup/_EsteriaControllerSetup.toc'})
        manifest = addons.java_manifest(first).splitlines()
        self.assertTrue(manifest[0].startswith('P\testeria-controller-addons\t' + addons.sha256((first / addons.DESCRIPTOR).read_bytes())))
        self.assertEqual(len(manifest), 7)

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


class HeroAdvancementTest(unittest.TestCase):
    def test_the_cursor_scrolls_the_class_rail(self):
        interpreter = next((shutil.which(name) for name in ('lua5.1', 'luajit', 'lua', 'texlua') if shutil.which(name)), None)
        if interpreter is None:
            self.skipTest('no Lua interpreter on this host')
        with tempfile.TemporaryDirectory() as temp:
            harness = Path(temp) / 'harness.lua'
            harness.write_text(HERO_HARNESS)
            completed = subprocess.run([interpreter, str(harness), str(SETUP / 'HeroAdvancement.lua')],
                                       capture_output=True, text=True, timeout=60)
        self.assertEqual(completed.returncode, 0, completed.stdout + completed.stderr)
        self.assertIn('hero harness passed', completed.stdout)

    def test_the_toc_loads_it_after_the_setup(self):
        files = [line for line in (SETUP / '_EsteriaControllerSetup.toc').read_text().splitlines() if line and not line.startswith('#')]
        self.assertEqual(files, ['Setup.lua', 'HeroAdvancement.lua'])


# ClasslessWildcard's class rail as its source at EsteriaWoW ccb64f0 builds it (rows with classId,
# listed and slot; twelve visible; a wheel script moving railOffset), and ConsolePort's exposed cursor.
HERO_HARNESS = r'''
local file = arg[1]
local frames = {}
local function newFrame(kind, name, parent)
  local f = {kind = kind, scripts = {}, children = {}, shown = true, parent = parent, events = {}, wheel = false}
  function f:GetChildren() return unpack(self.children) end
  function f:IsMouseWheelEnabled() return self.wheel end
  function f:EnableMouseWheel(on) self.wheel = on end
  function f:EnableMouse(on) self.mouse = on end
  function f:GetScript(n) return self.scripts[n] end
  function f:SetScript(n, fn) self.scripts[n] = fn end
  function f:HookScript(n, fn) local old = self.scripts[n]; self.scripts[n] = function(...) if old then old(...) end; fn(...) end end
  function f:IsObjectType(t) return self.kind == t end
  function f:IsShown() return self.shown end
  function f:Show() if not self.shown then self.shown = true; if self.scripts.OnShow then self.scripts.OnShow(self) end end end
  function f:Hide() if self.shown then self.shown = false; if self.scripts.OnHide then self.scripts.OnHide(self) end end end
  function f:GetParent() return self.parent end
  function f:SetWidth() end; function f:SetHeight() end; function f:SetPoint() end; function f:SetAlpha() end
  function f:RegisterEvent(e) self.events[e] = true end
  function f:UnregisterEvent(e) self.events[e] = nil end
  function f:Click() if self.scripts.OnClick then self.scripts.OnClick(self, 'LeftButton') end end
  if parent then table.insert(parent.children, f) end
  if name then _G[name] = f end
  table.insert(frames, f)
  return f
end
CreateFrame = newFrame
local function fire(event, ...) for _, f in ipairs(frames) do if f.events[event] and f.scripts.OnEvent then f.scripts.OnEvent(f, event, ...) end end end
local function tick() for _, f in ipairs(frames) do if f.shown and f.scripts.OnUpdate then f.scripts.OnUpdate(f, 0.1) end end end
local function check(ok, what) if not ok then error('failed: ' .. what, 2) end end

local panel = newFrame('Frame', 'ClasslessWildcardFrame')
panel.shown = false
local header = newFrame('Button', nil, panel)
local rail = newFrame('Frame', nil, panel)
local ROWS, offset, rows = 12, 0, {}
local function layout()
  local n = 0
  for _, b in ipairs(rows) do if b.listed then n = n + 1; b.slot = n end end
  offset = math.max(0, math.min(offset, n - ROWS))
  for _, b in ipairs(rows) do b.shown = b.listed and b.slot > offset and b.slot <= offset + ROWS end
end
local function addRow(classId, listed)
  local b = newFrame('Button', nil, rail); b.classId = classId; b.listed = listed ~= false
  rows[#rows + 1] = b; layout(); return b
end
for i = 1, 20 do addRow(i, i ~= 6) end            -- Death Knight switched off: 19 listed rows
rail:EnableMouseWheel(true)
rail:SetScript('OnMouseWheel', function(_, delta) offset = offset - delta; layout() end)
local function row(slot) for _, b in ipairs(rows) do if b.listed and b.slot == slot then return b end end end

local current, placed = nil, 0
ConsolePort = {GetCurrentNode = function() return current end, SetCurrentNode = function(_, node) placed = placed + 1; current = node end}

dofile(file)
fire('ADDON_LOADED', 'ClasslessWildcard')
check(_G.EsteriaHeroAdvancementRailBar == nil, 'nothing is attached before login')
fire('PLAYER_LOGIN')
local bar = _G.EsteriaHeroAdvancementRailBar
check(bar ~= nil and bar:GetParent() == rail, 'the scroll bar belongs to the rail')
local firstSlider
for _, child in ipairs({rail:GetChildren()}) do if child.kind == 'Slider' then firstSlider = firstSlider or child end end
check(firstSlider == bar, 'the bar is the rail\'s first Slider child')
local up, down = bar:GetChildren()
check(up == _G.EsteriaHeroAdvancementRailUp and down == _G.EsteriaHeroAdvancementRailDown, 'its children are up, then down')

panel:Show()
current = row(12); tick()
check(offset == 1 and current == row(12) and placed == 1, 'the last visible row scrolls the rail down one')
current = row(13); tick()
check(offset == 2, 'and the next one')
current = row(7); tick()
check(offset == 2, 'a row inside the view scrolls nothing')
current = row(3); tick()
check(offset == 1, 'the first visible row scrolls the rail up one')
current = header; tick()
check(offset == 1, 'other controls are left alone')
for _ = 1, 10 do down:Click() end
check(offset == 7, 'the scroll buttons turn the wheel, as far as the list goes')
up:Click()
check(offset == 6, 'and back')
down:Click()
current = row(19); tick()
check(offset == 7, 'the last row of the list scrolls nothing further')
addRow(40)                                        -- an imported class arrives later
current = row(14); tick(); current = row(19); tick()
check(offset == 8, 'a row added later is reached the same way')
panel:Hide()
current = row(9); tick(); current = row(20); tick()
check(offset == 8, 'nothing moves while the panel is closed')
print('hero harness passed')
'''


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
