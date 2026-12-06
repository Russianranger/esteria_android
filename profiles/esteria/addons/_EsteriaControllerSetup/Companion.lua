-- SPDX-License-Identifier: GPL-3.0-only
-- The bottom-screen companion's game data, for Esteria for Android on a dual-screen device (the AYN Thor).
--
-- The client's EsteriaCompanion extension links the game to the app; without it (another client, or the
-- companion turned off in the app) this file does nothing. Through EsteriaCompanion_Send it sends JSON:
--   quests     the quest log as the quest log lists it: zone headers and quests, each with its line; a
--              collapsed header's quests are not listed, as in the log; a long log is kept under one
--              message's size (see QUEST_BUDGET)
--   questinfo  one quest's description, objectives text and rewards
--   bags       the backpack and bags: item id, name, icon, count, quality
--   iteminfo   one item's tooltip lines
--   map        the player's zone map: file, floor, explored overlays, quest markers, position
--   pos        position and facing, five times a second while the app shows the map
--   player     money, level, zone, combat
--   use        whether an item is ready to use (or why not)
--   ready      the game UI is loaded (after a login, a reload or a loading screen)
--   error      the first Lua error of one part of this file (it is caught, never shown in the game)
-- and answers the app's commands (ESTERIA_COMPANION_COMMAND):
--   hello                        send everything again
--   page map|bags|quests         the page the app shows
--   track <questID>, untrack <questID>, questinfo <questID>
--   expand <line>, collapse <line>      a zone header of the quest log
--   iteminfo <bag> <slot>
--   use <bag> <slot>, usequest <questID>
-- Using an item needs a real key press. "use" points the companion's secure button at the item (only out
-- of combat, when the game allows that, and not while a vendor, bank, mailbox, trade or auction window
-- would turn the use into a sale or a transfer) and the app then presses the button's key,
-- ALT-CTRL-SHIFT-F12. The button is the stock SecureActionButtonTemplate with type "item", so a use is
-- what a right click in the bags does: equippable items are equipped.

if type(EsteriaCompanion_Send) ~= 'function' or type(EsteriaCompanion_IsConnected) ~= 'function' then return end

local USE_KEY = 'ALT-CTRL-SHIFT-F12'
-- Seconds between two snapshots of one kind. The quest log changes many times a second in a fight, and
-- the map (with its quest markers) only matters when the zone or a quest changes.
local SEND_GAP = { quests = 0.5, bags = 0.25, map = 1, player = 0.25 }
local POSITION_GAP = 0.2     -- seconds between position updates while the map shows

-- JSON ---------------------------------------------------------------------------------------------------
local arrayMeta = {}
local function array() return setmetatable({}, arrayMeta) end

local escapes = { ['"'] = '\\"', ['\\'] = '\\\\', ['\n'] = '\\n', ['\r'] = '\\r', ['\t'] = '\\t' }
local function quote(text)
	return '"' .. tostring(text):gsub('[%c"\\]', function(c)
		return escapes[c] or string.format('\\u%04x', c:byte())
	end) .. '"'
end

local encodeInto
function encodeInto(value, out)
	local kind = type(value)
	if kind == 'string' then
		out[#out + 1] = quote(value)
	elseif kind == 'number' then
		if value ~= value or value == math.huge or value == -math.huge then value = 0 end
		out[#out + 1] = string.format('%.14g', value)
	elseif kind == 'boolean' then
		out[#out + 1] = value and 'true' or 'false'
	elseif kind == 'table' then
		if getmetatable(value) == arrayMeta then
			out[#out + 1] = '['
			for i = 1, #value do
				if i > 1 then out[#out + 1] = ',' end
				encodeInto(value[i], out)
			end
			out[#out + 1] = ']'
		else
			local keys = {}
			for key in pairs(value) do keys[#keys + 1] = tostring(key) end
			table.sort(keys)
			out[#out + 1] = '{'
			for i, key in ipairs(keys) do
				if i > 1 then out[#out + 1] = ',' end
				out[#out + 1] = quote(key)
				out[#out + 1] = ':'
				encodeInto(value[key], out)
			end
			out[#out + 1] = '}'
		end
	else
		out[#out + 1] = 'null'
	end
end

local function encode(value)
	local out = {}
	encodeInto(value, out)
	return table.concat(out)
end

-- A table is encoded here; a string is JSON built already (the quest log, which builds its own).
local function send(value)
	if type(value) == 'string' then return EsteriaCompanion_Send(value) end
	return EsteriaCompanion_Send(encode(value))
end

-- Snapshots ----------------------------------------------------------------------------------------------
local function hex(r, g, b)
	return string.format('%02x%02x%02x', math.floor((r or 1) * 255 + 0.5), math.floor((g or 1) * 255 + 0.5), math.floor((b or 1) * 255 + 0.5))
end

-- The quest log's own difficulty color (FrameXML GetQuestDifficultyColor), as six hex digits.
local function difficulty(level)
	local color = GetQuestDifficultyColor and GetQuestDifficultyColor(level or 0)
	if type(color) == 'table' then return hex(color.r, color.g, color.b) end
	return 'ffd100'
end

local function questIndex(questID)
	for i = 1, GetNumQuestLogEntries() do
		local _, _, _, _, isHeader, _, _, _, id = GetQuestLogTitle(i)
		if not isHeader and id == questID then return i end
	end
end

-- The Esteria quest log holds up to 1000 quests, more than one message carries (256 KiB). Past half the
-- budget a quest that is not tracked goes without its objectives (brief; its details still have them);
-- past the whole budget untracked quests are left out from the end and counted in "more".
local QUEST_BUDGET = 192 * 1024

local function quests()
	local parts, keep, size, more, header = {}, {}, 0, 0, ''
	local entries = GetNumQuestLogEntries()
	for i = 1, entries do
		local title, level, tag, _, isHeader, isCollapsed, isComplete, isDaily, questID = GetQuestLogTitle(i)
		local line
		if isHeader then
			header = title or ''
			line = { header = header, collapsed = isCollapsed and true or false, index = i }
		elseif title then
			local _, itemIcon = GetQuestLogSpecialItemInfo(i)
			local watched = IsQuestWatched(i) and true or false
			line = {
				id = questID or 0, index = i, title = title, level = level or 0, tag = tag or '', header = header, color = difficulty(level),
				complete = isComplete == 1 and 1 or (isComplete == -1 and -1 or 0), daily = isDaily and true or false,
				watched = watched, item = itemIcon or '',
			}
			if watched or size < QUEST_BUDGET / 2 then
				local objectives = array()
				for j = 1, GetNumQuestLeaderBoards(i) or 0 do
					local text, _, finished = GetQuestLogLeaderBoard(j, i)
					objectives[#objectives + 1] = { text = text or '', done = finished and true or false }
				end
				line.objectives = objectives
			else
				line.brief = true
			end
		end
		if line then
			local text = encode(line)
			parts[#parts + 1] = text
			keep[#parts] = isHeader or line.watched
			size = size + #text + 1
		end
	end
	-- Still too long: untracked quests go from the end of the log, so tracked ones always stay.
	for i = #parts, 1, -1 do
		if size <= QUEST_BUDGET then break end
		if not keep[i] then
			size = size - #parts[i] - 1
			parts[i] = false
			more = more + 1
		end
	end
	local kept = {}
	for i = 1, #parts do if parts[i] then kept[#kept + 1] = parts[i] end end
	return '{"list":[' .. table.concat(kept, ',') .. '],"more":' .. more .. ',"t":"quests","watches":'
		.. (GetNumQuestWatches() or 0) .. '}'
end

local function rewards(count, info)
	local list = array()
	for i = 1, count or 0 do
		local name, icon, number, quality = info(i)
		list[#list + 1] = { name = name or '', icon = icon or '', count = number or 1, quality = quality or 1 }
	end
	return list
end

local function questInfo(questID)
	local index = questIndex(questID)
	if not index then return { t = 'questinfo', id = questID, missing = true } end
	local selected = GetQuestLogSelection()
	SelectQuestLogEntry(index)
	local description, objectives = GetQuestLogQuestText()
	local info = {
		t = 'questinfo', id = questID, description = description or '', objectives = objectives or '',
		rewards = rewards(GetNumQuestLogRewards(), GetQuestLogRewardInfo),
		choices = rewards(GetNumQuestLogChoices(), GetQuestLogChoiceInfo),
		money = GetQuestLogRewardMoney() or 0, xp = GetQuestLogRewardXP and GetQuestLogRewardXP() or 0,
	}
	SelectQuestLogEntry(selected or 0)
	return info
end

local function bags()
	local list = array()
	for bag = 0, NUM_BAG_SLOTS or 4 do
		local slots = GetContainerNumSlots(bag) or 0
		if slots > 0 then
			local items = array()
			for slot = 1, slots do
				local icon, count, locked, quality = GetContainerItemInfo(bag, slot)
				if icon then
					local id = GetContainerItemID(bag, slot) or 0
					local name, _, itemQuality = GetItemInfo(GetContainerItemLink(bag, slot) or id)
					items[#items + 1] = {
						slot = slot, id = id, icon = icon, count = count or 1, name = name or '',
						quality = itemQuality or (quality and quality >= 0 and quality) or 1, locked = locked and true or false,
					}
				end
			end
			local icon = bag == 0 and 'Interface\\Buttons\\Button-Backpack-Up'
				or GetInventoryItemTexture('player', ContainerIDToInventoryID(bag)) or ''
			list[#list + 1] = { bag = bag, slots = slots, name = GetBagName(bag) or '', icon = icon, items = items }
		end
	end
	return { t = 'bags', bags = list }
end

-- The world map must show the player's zone for positions; when the player has the map open, it is left
-- alone and the position comes from whatever it shows.
local function currentZone()
	if not (WorldMapFrame and WorldMapFrame:IsShown()) then SetMapToCurrentZone() end
end

-- Five times a second: the zone is set again only when the map no longer holds the player, and at most
-- every two seconds (a place without a map never holds the player, and each set redraws the world map).
local zoneSetAt = 0
local function position()
	local x, y = GetPlayerMapPosition('player')
	if (not x or (x == 0 and y == 0)) and GetTime() - zoneSetAt >= 2 then
		zoneSetAt = GetTime()
		currentZone()
		x, y = GetPlayerMapPosition('player')
	end
	return { t = 'pos', x = x or 0, y = y or 0, facing = GetPlayerFacing() or 0, file = (GetMapInfo()) or '' }
end

local function map()
	currentZone()
	local file = GetMapInfo()
	-- The detail tiles' names, as the stock WorldMapFrame_Update builds them: <file><n> or <file><level>_<n>.
	local level = GetCurrentMapDungeonLevel() or 0
	if DungeonUsesTerrainMap and DungeonUsesTerrainMap() then level = level - 1 end
	local tiles = ''
	if file and file ~= '' then
		tiles = 'Interface\\WorldMap\\' .. file .. '\\' .. file .. (level > 0 and (level .. '_') or '')
	end
	local overlays = array()
	for i = 1, GetNumMapOverlays() or 0 do
		local name, width, height, x, y = GetMapOverlayInfo(i)
		if name and name ~= '' then overlays[#overlays + 1] = { name = name, w = width or 0, h = height or 0, x = x or 0, y = y or 0 } end
	end
	local markers = array()
	local visible = QuestMapUpdateAllQuests() or 0
	QuestPOIUpdateIcons()
	for i = 1, visible do
		local questID = QuestPOIGetQuestIDByVisibleIndex(i)
		if questID then
			local complete, x, y = QuestPOIGetIconInfo(questID)
			if x and y then markers[#markers + 1] = { id = questID, x = x, y = y, complete = complete and true or false } end
		end
	end
	local x, y = GetPlayerMapPosition('player')
	return {
		t = 'map', file = file or '', tiles = tiles, floor = level, zone = GetRealZoneText() or '',
		subzone = GetSubZoneText() or '', x = x or 0, y = y or 0, facing = GetPlayerFacing() or 0,
		overlays = overlays, markers = markers,
	}
end

local function player()
	return {
		t = 'player', money = GetMoney() or 0, level = UnitLevel('player') or 0, zone = GetRealZoneText() or '',
		subzone = GetSubZoneText() or '', combat = InCombatLockdown() and true or false,
	}
end

-- Item tooltips --------------------------------------------------------------------------------------------
local scan = CreateFrame('GameTooltip', 'EsteriaCompanionTooltip', nil, 'GameTooltipTemplate')

local function itemInfo(bag, slot)
	scan:SetOwner(WorldFrame, 'ANCHOR_NONE')
	scan:ClearLines()
	scan:SetBagItem(bag, slot)
	local lines = array()
	for i = 1, scan:NumLines() do
		local left, right = _G['EsteriaCompanionTooltipTextLeft' .. i], _G['EsteriaCompanionTooltipTextRight' .. i]
		local text = left and left:GetText()
		if text or (right and right:IsShown() and right:GetText()) then
			local line = { text = text or '', color = left and hex(left:GetTextColor()) or 'ffffff' }
			if right and right:IsShown() and right:GetText() then
				line.right = right:GetText()
				line.rightColor = hex(right:GetTextColor())
			end
			lines[#lines + 1] = line
		end
	end
	scan:Hide()
	local icon, count = GetContainerItemInfo(bag, slot)
	return { t = 'iteminfo', bag = bag, slot = slot, icon = icon or '', count = count or 0, lines = lines }
end

-- Using items through a real key press ------------------------------------------------------------------
local use = CreateFrame('Button', 'EsteriaCompanionUse', UIParent, 'SecureActionButtonTemplate')
use:SetAttribute('type', 'item')
use:Hide()
-- One press per use: the button forgets the item once it has been used.
use:SetScript('PostClick', function(self)
	if not InCombatLockdown() then self:SetAttribute('item', nil) end
end)
local bound = false

local function bind()
	if bound or InCombatLockdown() then return end
	SetOverrideBindingClick(use, true, USE_KEY, 'EsteriaCompanionUse')
	bound = true
end

-- With a vendor, bank, mailbox, trade or auction window open, the game's own "use" of a bag item sells,
-- stores or attaches it instead; the companion only uses items.
local WINDOWS = { 'MerchantFrame', 'BankFrame', 'GuildBankFrame', 'MailFrame', 'TradeFrame', 'AuctionFrame' }

local function windowOpen()
	for _, name in ipairs(WINDOWS) do
		local frame = _G[name]
		if type(frame) == 'table' and frame.IsShown and frame:IsShown() then return true end
	end
	return false
end

local function prepareUse(item, reply)
	if InCombatLockdown() then
		reply.ok, reply.reason = false, 'combat'
	elseif windowOpen() then
		reply.ok, reply.reason = false, 'window'
	elseif not item then
		reply.ok, reply.reason = false, 'missing'
	else
		bind()
		use:SetAttribute('item', item)
		reply.ok, reply.key = bound, USE_KEY
		if not bound then reply.reason = 'binding' end
	end
	return reply
end

-- The link ---------------------------------------------------------------------------------------------
local page, dirty, sentAt, since, lastPosition = '', {}, {}, 0, nil

-- A Lua error here must not reach the player (an OnUpdate error would repeat every frame): each part
-- runs protected, and its first error goes to the app's launcher log instead.
local reported = {}
local function guarded(where, fn, ...)
	local ok, result = pcall(fn, ...)
	if ok then return result end
	if not reported[where] then
		reported[where] = true
		send({ t = 'error', where = where, message = string.sub(tostring(result), 1, 300) })
	end
end
local builders = { quests = quests, bags = bags, map = map, player = player }

local function mark(...)
	for i = 1, select('#', ...) do dirty[select(i, ...)] = true end
end

local commands = {}
function commands.hello()
	mark('quests', 'bags', 'map', 'player')
	sentAt = {}
end
function commands.page(name)
	page = name or ''
	lastPosition = nil
	if page == 'map' then mark('map') end
end
function commands.track(id)
	local index = questIndex(tonumber(id))
	if index and not IsQuestWatched(index) then
		AddQuestWatch(index)
		if WatchFrame_Update then WatchFrame_Update() end
		if QuestLog_Update and QuestLogFrame and QuestLogFrame:IsShown() then QuestLog_Update() end
	end
	mark('quests')
end
function commands.untrack(id)
	local index = questIndex(tonumber(id))
	if index and IsQuestWatched(index) then
		RemoveQuestWatch(index)
		if WatchFrame_Update then WatchFrame_Update() end
		if QuestLog_Update and QuestLogFrame and QuestLogFrame:IsShown() then QuestLog_Update() end
	end
	mark('quests')
end
-- A zone header of the quest log, by its line: the log's own expand and collapse, kept by the game.
local function header(index)
	index = tonumber(index)
	if not index or index < 1 or index > GetNumQuestLogEntries() then return end
	local _, _, _, _, isHeader, isCollapsed = GetQuestLogTitle(index)
	if isHeader then return index, isCollapsed and true or false end
end
function commands.expand(index)
	local line, collapsed = header(index)
	if line and collapsed then ExpandQuestHeader(line) end
	mark('quests')
end
function commands.collapse(index)
	local line, collapsed = header(index)
	if line and not collapsed then CollapseQuestHeader(line) end
	mark('quests')
end
function commands.questinfo(id) send(questInfo(tonumber(id) or 0)) end
function commands.iteminfo(bag, slot)
	bag, slot = tonumber(bag), tonumber(slot)
	if bag and slot then send(itemInfo(bag, slot)) end
end
function commands.use(bag, slot)
	bag, slot = tonumber(bag), tonumber(slot)
	local item = bag and slot and GetContainerItemInfo(bag, slot) and (bag .. ' ' .. slot)
	send(prepareUse(item, { t = 'use', bag = bag or -1, slot = slot or -1 }))
end
function commands.usequest(id)
	local index = questIndex(tonumber(id))
	local link = index and GetQuestLogSpecialItemInfo(index)
	local name = link and GetItemInfo(link)
	send(prepareUse(name, { t = 'use', quest = tonumber(id) or 0 }))
end

local function run(text)
	local words = {}
	for word in tostring(text):gmatch('%S+') do words[#words + 1] = word end
	local handler = commands[words[1] or '']
	if handler then guarded('command ' .. words[1], handler, unpack(words, 2)) end
end

local watcher = CreateFrame('Frame')
watcher:SetScript('OnUpdate', function(_, elapsed)
	-- Nothing is built while the app is not connected (the companion is off, or the app has not answered):
	-- the marks wait, and the app's hello marks everything again when it connects.
	if not EsteriaCompanion_IsConnected() then return end
	since = since + elapsed
	local now = GetTime()
	for kind, build in pairs(builders) do
		-- The map is built only while the app shows it; it stays marked until then.
		if dirty[kind] and (kind ~= 'map' or page == 'map') and now - (sentAt[kind] or 0) >= SEND_GAP[kind] then
			dirty[kind] = nil
			sentAt[kind] = now
			local snapshot = guarded(kind, build)
			if snapshot then send(snapshot) end
		end
	end
	if page == 'map' and since >= POSITION_GAP then
		since = 0
		local current = guarded('pos', position)
		local key = current and string.format('%.4f %.4f %.2f %s', current.x, current.y, current.facing, current.file)
		if key and key ~= lastPosition then
			lastPosition = key
			send(current)
		end
	end
end)

watcher:SetScript('OnEvent', function(_, event, ...)
	if event == 'ESTERIA_COMPANION_COMMAND' then
		run(...)
	elseif event == 'QUEST_LOG_UPDATE' or event == 'QUEST_WATCH_UPDATE' then
		mark('quests', 'map')
	elseif event == 'BAG_UPDATE' or event == 'ITEM_LOCK_CHANGED' or event == 'GET_ITEM_INFO_RECEIVED' then
		mark('bags')
	elseif event == 'PLAYER_MONEY' or event == 'PLAYER_LEVEL_UP' then
		mark('player')
	elseif event == 'ZONE_CHANGED' or event == 'ZONE_CHANGED_INDOORS' or event == 'ZONE_CHANGED_NEW_AREA' then
		mark('map', 'player')
	elseif event == 'PLAYER_REGEN_DISABLED' or event == 'PLAYER_REGEN_ENABLED' then
		if event == 'PLAYER_REGEN_ENABLED' then bind() end
		mark('player')
	elseif event == 'PLAYER_ENTERING_WORLD' then
		-- After a login, a reload or a loading screen: the app sends its page again, which this file
		-- forgets on a reload and may have missed before it loaded.
		send({ t = 'ready' })
		bind()
		mark('quests', 'bags', 'map', 'player')
	end
end)

-- Not BAG_UPDATE_COOLDOWN: it fires with every global cooldown, and the companion shows no cooldowns.
for _, event in ipairs({ 'ESTERIA_COMPANION_COMMAND', 'QUEST_LOG_UPDATE', 'QUEST_WATCH_UPDATE', 'BAG_UPDATE', 'ITEM_LOCK_CHANGED',
		'GET_ITEM_INFO_RECEIVED', 'PLAYER_MONEY', 'PLAYER_LEVEL_UP', 'ZONE_CHANGED', 'ZONE_CHANGED_INDOORS',
		'ZONE_CHANGED_NEW_AREA', 'PLAYER_REGEN_DISABLED', 'PLAYER_REGEN_ENABLED', 'PLAYER_ENTERING_WORLD' }) do
	pcall(watcher.RegisterEvent, watcher, event)
end
