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
                                                            '_EsteriaControllerSetup/Companion.lua',
                                                            '_EsteriaControllerSetup/_EsteriaControllerSetup.toc'})
        manifest = addons.java_manifest(first).splitlines()
        self.assertTrue(manifest[0].startswith('P\testeria-controller-addons\t' + addons.sha256((first / addons.DESCRIPTOR).read_bytes())))
        self.assertEqual(len(manifest), 8)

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
        self.assertEqual(files, ['Setup.lua', 'HeroAdvancement.lua', 'Companion.lua'])


def lua_interpreter():
    return next((shutil.which(name) for name in ('lua5.1', 'luajit', 'lua', 'texlua') if shutil.which(name)), None)


class CompanionTest(unittest.TestCase):
    """Companion.lua against a model of the 3.3.5 API the reconstructed client registers (QuestLog_Scripts,
    ContainerFrame_Scripts, WorldMap_Scripts) and the EsteriaCompanion extension's two functions."""

    def run_harness(self, scenario):
        interpreter = lua_interpreter()
        if interpreter is None:
            self.skipTest('no Lua interpreter on this host')
        with tempfile.TemporaryDirectory() as temp:
            harness = Path(temp) / 'harness.lua'
            harness.write_text(COMPANION_HARNESS + scenario)
            completed = subprocess.run([interpreter, str(harness), str(SETUP / 'Companion.lua')],
                                       capture_output=True, text=True, timeout=60)
        self.assertEqual(completed.returncode, 0, completed.stdout + completed.stderr)
        sent = [json.loads(line[5:]) for line in completed.stdout.splitlines() if line.startswith('SENT ')]
        notes = [line[5:] for line in completed.stdout.splitlines() if line.startswith('NOTE ')]
        return sent, notes

    def test_dungeon_floors_name_their_tiles_like_the_stock_map(self):
        sent, _ = self.run_harness(
            "function GetMapInfo() return 'Ulduar', 668 end\n"
            "function GetCurrentMapDungeonLevel() return 3 end\n"
            "function DungeonUsesTerrainMap() return 1 end\n"
            "load_addon()\ncommand('page map')\ntick(0.3)\n")
        game_map = next(message for message in sent if message['t'] == 'map')
        self.assertEqual((game_map['tiles'], game_map['floor']), ('Interface\\WorldMap\\Ulduar\\Ulduar2_', 2))

    def test_headers_expand_and_collapse_through_the_quest_log(self):
        _, notes = self.run_harness(
            "function ExpandQuestHeader(i) note('expand ' .. i) end\n"
            "function CollapseQuestHeader(i) note('collapse ' .. i) end\n"
            "load_addon()\n"
            "command('expand 1')\ncommand('expand 2')\ncommand('collapse 2')\ncommand('collapse 1')\n"
            "command('collapse 3')\ncommand('expand 99')\ncommand('expand x')\n")
        self.assertEqual(notes, ['expand 1', 'collapse 2'])

    def test_a_thousand_quest_log_fits_one_message(self):
        sent, _ = self.run_harness(
            "quests = {{'A zone with a long name for this test', 0, '', 0, 1, nil}}\n"
            "for i = 1, 1000 do quests[#quests + 1] = {'A quest title long enough to matter ' .. i, 60, 'Elite', 0, nil, nil, nil, nil, 20000 + i} end\n"
            "GetNumQuestLeaderBoards = function(i) return 3 end\n"
            "GetQuestLogLeaderBoard = function(j, i) return 'Objective number ' .. j .. ' of quest line ' .. i .. ': 0/10', 'monster', nil end\n"
            "GetQuestLogSpecialItemInfo = function(i) end\n"
            "IsQuestWatched = function(i) return i == 1000 end\n"
            "load_addon()\nfire('PLAYER_ENTERING_WORLD')\ntick(1)\n")
        message = next(m for m in sent if m['t'] == 'quests')
        size = len(json.dumps(message, separators=(',', ':')).encode())
        self.assertLess(size, 256 * 1024)
        lines = message['list']
        quests = [line for line in lines if 'id' in line]
        brief = [line for line in quests if line.get('brief')]
        # Every line is either listed or counted; early quests keep objectives, later ones go brief,
        # and the tracked quest keeps its objectives wherever it is.
        self.assertEqual(len(lines) + message['more'], 1001)
        self.assertTrue(brief and 'objectives' in quests[0] and 'objectives' not in brief[0])
        tracked = [line for line in quests if line['watched']]
        self.assertEqual([line['id'] for line in tracked], [20999])
        self.assertIn('objectives', tracked[0])
        self.assertGreater(message['more'], 0)

    def test_errors_are_caught_and_reported_once(self):
        sent, notes = self.run_harness(
            "load_addon()\n"
            "GetMoney = function() error('money is broken') end\n"
            "GetContainerItemInfo = nil\n"
            "fire('PLAYER_ENTERING_WORLD')\ntick(1)\nfire('PLAYER_MONEY')\ntick(1)\n"
            "command('use 0 2')\ncommand('use 0 2')\nnote('still running')\n")
        errors = [message for message in sent if message['t'] == 'error']
        # Snapshot order follows a Lua table walk; each part reports once.
        self.assertEqual(sorted(error['where'] for error in errors), ['bags', 'command use', 'player'])
        self.assertIn('money is broken', next(error for error in errors if error['where'] == 'player')['message'])
        self.assertTrue(all(len(error['message']) <= 300 for error in errors))
        self.assertEqual(notes[-1], 'still running')
        self.assertIn('quests', [message['t'] for message in sent])

    def test_the_use_button_forgets_its_item_after_a_press(self):
        _, notes = self.run_harness(
            "load_addon()\nfire('PLAYER_ENTERING_WORLD')\ncommand('use 0 2')\n"
            "EsteriaCompanionUse.scripts.PostClick(EsteriaCompanionUse)\n"
            "command('use 0 2')\ninCombat = true\nEsteriaCompanionUse.scripts.PostClick(EsteriaCompanionUse)\n")
        # In combat the attribute cannot change; the next use out of combat replaces it.
        self.assertEqual(notes, ['binding ALT-CTRL-SHIFT-F12 EsteriaCompanionUse', 'item 0 2', 'item nil', 'item 0 2'])

    def test_nothing_is_built_while_the_app_is_away(self):
        sent, notes = self.run_harness(
            "linked = false\n"
            "local built = 0\n"
            "local realQuests = GetNumQuestLogEntries\n"
            "GetNumQuestLogEntries = function() built = built + 1 return realQuests() end\n"
            "load_addon()\nfire('PLAYER_ENTERING_WORLD')\nfire('QUEST_LOG_UPDATE')\ntick(1)\ntick(1)\n"
            "note('while away ' .. built)\n"
            "linked = true\ntick(1)\nnote('after ' .. built)\n")
        self.assertEqual(notes[-2:], ['while away 0', 'after 1'])
        # The ready message went nowhere while away; the snapshots marked then are built once connected.
        self.assertEqual(sorted(message['t'] for message in sent), ['bags', 'player', 'quests'])

    def test_nothing_runs_without_the_link(self):
        sent, notes = self.run_harness('EsteriaCompanion_Send = nil\nlocal before = #frames\nload_addon()\nnote(#frames - before)\n')
        self.assertEqual(sent, [])
        self.assertEqual(notes, ['0'])

    def test_snapshots_and_commands(self):
        sent, notes = self.run_harness(COMPANION_SCENARIO)
        kinds = [message['t'] for message in sent]
        # Login says the UI is ready, then sends quests, bags and the player; the map waits until the app shows it.
        self.assertEqual(sent[0], {'t': 'ready'})
        first = {message['t']: message for message in sent[1:4]}
        self.assertEqual(set(first), {'quests', 'bags', 'player'})
        quests = first['quests']['list']
        self.assertEqual(quests[0], {'header': 'Eversong Woods', 'collapsed': True, 'index': 1})
        self.assertEqual(quests[1], {'header': 'Sunstrider Isle', 'collapsed': False, 'index': 2})
        self.assertEqual(quests[2]['title'], 'Solanian\'s Belongings')
        self.assertEqual(quests[2]['objectives'], [{'text': 'Scrying Orb: 0/1', 'done': False}, {'text': 'Journal: 1/1', 'done': True}])
        self.assertEqual((quests[2]['id'], quests[2]['index'], quests[2]['level'], quests[2]['watched'], quests[2]['complete'],
                          quests[2]['header']), (8330, 3, 4, False, 0, 'Sunstrider Isle'))
        self.assertEqual(quests[3]['complete'], 1)
        # Each quest carries GetQuestDifficultyColor's answer (the harness's stand-in: yellow below 5, orange from 5).
        self.assertEqual((quests[2]['color'], quests[3]['color']), ('ffd100', 'ff8040'))
        bags = first['bags']['bags']
        self.assertEqual([bag['bag'] for bag in bags], [0, 1])
        self.assertEqual(bags[0]['icon'], 'Interface\\Buttons\\Button-Backpack-Up')
        self.assertEqual(bags[0]['items'], [{'slot': 2, 'id': 6948, 'icon': 'Interface\\Icons\\INV_Misc_Rune_01', 'count': 1,
                                             'name': 'Hearthstone', 'quality': 1, 'locked': False}])
        self.assertEqual(bags[1]['items'][0]['count'], 5)
        self.assertEqual(first['player']['money'], 12345)
        self.assertIn('map', kinds)
        game_map = next(message for message in sent if message['t'] == 'map')
        self.assertEqual((game_map['file'], game_map['zone'], game_map['floor']), ('EversongWoods', 'Eversong Woods', 0))
        self.assertEqual(game_map['tiles'], 'Interface\\WorldMap\\EversongWoods\\EversongWoods')
        self.assertEqual(game_map['overlays'], [{'name': 'SunstriderIsle', 'w': 512, 'h': 512, 'x': 100, 'y': 20}])
        self.assertEqual(game_map['markers'], [{'id': 8330, 'x': 0.3, 'y': 0.4, 'complete': False}])
        positions = [message for message in sent if message['t'] == 'pos']
        self.assertTrue(positions and positions[-1]['x'] == 0.25 and positions[-1]['file'] == 'EversongWoods')
        info = next(message for message in sent if message['t'] == 'questinfo')
        self.assertEqual((info['id'], info['description'], info['money'], info['rewards'][0]['name']),
                         (8330, 'Find the orb.\nBring it back.', 250, 'Sunstrider Ring'))
        item = next(message for message in sent if message['t'] == 'iteminfo')
        self.assertEqual(item['lines'][0], {'text': 'Hearthstone', 'color': 'ffffff'})
        self.assertEqual(item['lines'][1], {'text': 'Use: Return home', 'color': '00ff00', 'right': 'Cooldown', 'rightColor': 'ff0000'})
        uses = [message for message in sent if message['t'] == 'use']
        self.assertEqual(uses[0], {'t': 'use', 'bag': 0, 'slot': 2, 'ok': True, 'key': 'ALT-CTRL-SHIFT-F12'})
        self.assertEqual(uses[1], {'t': 'use', 'bag': 0, 'slot': 2, 'ok': False, 'reason': 'combat'})
        self.assertEqual(uses[2], {'t': 'use', 'bag': 0, 'slot': 9, 'ok': False, 'reason': 'missing'})
        self.assertEqual(uses[3], {'t': 'use', 'bag': 0, 'slot': 2, 'ok': False, 'reason': 'window'})
        self.assertEqual(uses[4], {'t': 'use', 'quest': 8330, 'ok': True, 'key': 'ALT-CTRL-SHIFT-F12'})
        self.assertEqual(len(uses), 5)
        # The quest is the log's third line (two headers come first); a hello resends all four snapshots
        # because the app shows the map.
        self.assertEqual(notes, ['binding ALT-CTRL-SHIFT-F12 EsteriaCompanionUse', 'item 0 2', 'watch 3', 'item Orb of Truth',
                                 'unwatch 3', 'quests resent after track', 'hello resends 4'])
        tracked = [message for message in sent if message['t'] == 'quests' and message['list'][2]['watched']]
        self.assertEqual(len(tracked), 1)


# A model of the client's API for Companion.lua. Lines "SENT <json>" are EsteriaCompanion_Send's text.
COMPANION_HARNESS = r'''
local file = arg[1]
frames = {}
local now = 100
function note(text) print('NOTE ' .. tostring(text)) end
function GetTime() return now end
local function newFrame(kind, name, parent)
  local f = {kind = kind, scripts = {}, events = {}, attributes = {}, shown = true}
  function f:SetScript(n, fn) self.scripts[n] = fn end
  function f:RegisterEvent(e) self.events[e] = true end
  function f:SetAttribute(k, v) self.attributes[k] = v; if k == 'item' then note('item ' .. tostring(v)) end end
  function f:Hide() self.shown = false end
  function f:Show() self.shown = true end
  function f:IsShown() return self.shown end
  if name then _G[name] = f end
  frames[#frames + 1] = f
  return f
end
function CreateFrame(kind, name, parent, template)
  local f = newFrame(kind, name, parent)
  if template == 'GameTooltipTemplate' then
    local lines = {}
    function f:SetOwner() end
    function f:ClearLines() lines = {} end
    function f:SetBagItem(bag, slot)
      lines = {{'Hearthstone', {1, 1, 1}}, {'Use: Return home', {0, 1, 0}, 'Cooldown', {1, 0, 0}}}
      for i, line in ipairs(lines) do
        local left = {text = line[1], color = line[2]}
        function left:GetText() return self.text end
        function left:GetTextColor() return unpack(self.color) end
        local right = {text = line[3], color = line[4] or {1, 1, 1}}
        function right:GetText() return self.text end
        function right:IsShown() return self.text ~= nil end
        function right:GetTextColor() return unpack(self.color) end
        _G[name .. 'TextLeft' .. i], _G[name .. 'TextRight' .. i] = left, right
      end
    end
    function f:NumLines() return #lines end
  end
  return f
end
UIParent, WorldFrame = newFrame('Frame'), newFrame('Frame')
WorldMapFrame = newFrame('Frame'); WorldMapFrame:Hide()
local inCombat = false
function InCombatLockdown() return inCombat end
function SetOverrideBindingClick(owner, priority, key, button) note('binding ' .. key .. ' ' .. button) end
NUM_BAG_SLOTS = 4
quests = {
  {'Eversong Woods', 0, '', 0, 1, 1},
  {'Sunstrider Isle', 0, '', 0, 1, nil},
  {"Solanian's Belongings", 4, '', 0, nil, nil, nil, nil, 8330},
  {'Report to Lanthan Perilon', 5, '', 0, nil, nil, 1, nil, 8335},
}
local watched = {}
function GetNumQuestLogEntries() return #quests end
function GetQuestLogTitle(i) local q = quests[i]; return q[1], q[2], q[3], q[4], q[5], q[6], q[7], q[8], q[9] end
function GetNumQuestLeaderBoards(i) return i == 3 and 2 or 0 end
function GetQuestLogLeaderBoard(j, i) if j == 1 then return 'Scrying Orb: 0/1', 'item', nil end return 'Journal: 1/1', 'item', 1 end
function GetQuestLogSpecialItemInfo(i) if i == 3 then return 'item:1234', 'Interface\\Icons\\INV_Orb' end end
function IsQuestWatched(i) return watched[i] end
function AddQuestWatch(i) watched[i] = true; note('watch ' .. i) end
function RemoveQuestWatch(i) watched[i] = nil; note('unwatch ' .. i) end
function GetNumQuestWatches() local n = 0; for _ in pairs(watched) do n = n + 1 end; return n end
local selection = 0
function GetQuestLogSelection() return selection end
function SelectQuestLogEntry(i) selection = i end
function GetQuestLogQuestText() return 'Find the orb.\nBring it back.', 'Find it.' end
function GetNumQuestLogRewards() return 1 end
function GetQuestLogRewardInfo(i) return 'Sunstrider Ring', 'Interface\\Icons\\INV_Jewelry_Ring_01', 1, 2 end
function GetNumQuestLogChoices() return 0 end
function GetQuestLogChoiceInfo(i) end
function GetQuestLogRewardMoney() return 250 end
function GetQuestLogRewardXP() return 400 end
local bagItems = {[0] = {[2] = {'Interface\\Icons\\INV_Misc_Rune_01', 1, nil, 1, 6948, 'Hearthstone'}},
                  [1] = {[1] = {'Interface\\Icons\\INV_Misc_Food_01', 5, nil, 1, 4540, 'Tough Hunk of Bread'}}}
function GetContainerNumSlots(bag) return bag == 0 and 16 or (bag == 1 and 6 or 0) end
function GetContainerItemInfo(bag, slot) local i = bagItems[bag] and bagItems[bag][slot]; if i then return i[1], i[2], i[3], i[4] end end
function GetContainerItemID(bag, slot) local i = bagItems[bag] and bagItems[bag][slot]; return i and i[5] end
function GetContainerItemLink(bag, slot) local i = bagItems[bag] and bagItems[bag][slot]; return i and ('item:' .. i[5]) end
function GetItemInfo(link)
  if link == 'item:1234' then return 'Orb of Truth', link, 1 end
  for _, bag in pairs(bagItems) do for _, i in pairs(bag) do if 'item:' .. i[5] == link then return i[6], link, i[4] end end end
end
function GetBagName(bag) return bag == 0 and 'Backpack' or 'Small Pouch' end
function ContainerIDToInventoryID(bag) return 19 + bag end
function GetInventoryItemTexture(unit, slot) return 'Interface\\Icons\\INV_Misc_Bag_09' end
function GetMoney() return 12345 end
function GetQuestDifficultyColor(level)
  if level >= 5 then return {r = 1, g = 0.5, b = 0.25} end
  return {r = 1, g = 0.82, b = 0}
end
function UnitLevel() return 5 end
function GetRealZoneText() return 'Eversong Woods' end
function GetSubZoneText() return 'Sunstrider Isle' end
local mapSet = false
function SetMapToCurrentZone() mapSet = true end
function GetPlayerMapPosition() if mapSet then return 0.25, 0.5 end return 0, 0 end
function GetPlayerFacing() return 1.5 end
function GetMapInfo() return 'EversongWoods', 668 end
function GetCurrentMapDungeonLevel() return 0 end
function GetNumMapOverlays() return 1 end
function GetMapOverlayInfo(i) return 'SunstriderIsle', 512, 512, 100, 20 end
function QuestMapUpdateAllQuests() return 1 end
function QuestPOIUpdateIcons() end
function QuestPOIGetQuestIDByVisibleIndex(i) return 8330, 3 end
function QuestPOIGetIconInfo(id) return false, 0.3, 0.4, 1 end
linked = true
EsteriaCompanion_Send = function(text) if not linked then return false end print('SENT ' .. text) return true end
EsteriaCompanion_IsConnected = function() return linked end

local watcherFrame
function load_addon()
  dofile(file)
  watcherFrame = frames[#frames]
end
function fire(event, ...) watcherFrame.scripts.OnEvent(watcherFrame, event, ...) end
function tick(seconds) now = now + seconds; watcherFrame.scripts.OnUpdate(watcherFrame, seconds) end
function command(text) fire('ESTERIA_COMPANION_COMMAND', text) end
'''

COMPANION_SCENARIO = '''
load_addon()
fire('PLAYER_ENTERING_WORLD')
tick(0.3)
command('page map')
tick(0.3)
tick(0.3)
command('questinfo 8330')
command('iteminfo 0 2')
command('use 0 2')
inCombat = true
command('use 0 2')
inCombat = false
command('use 0 9')
MerchantFrame = CreateFrame('Frame', 'MerchantFrame')
command('use 0 2')
MerchantFrame:Hide()
command('track 8330')
command('usequest 8330')
tick(0.3)
command('untrack 8330')
note('quests resent after track')
command('hello')
local count = 0
local realSend = EsteriaCompanion_Send
EsteriaCompanion_Send = function(text) count = count + 1 return realSend(text) end
tick(0.3)
note('hello resends ' .. count)
'''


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
