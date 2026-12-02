-- SPDX-License-Identifier: GPL-3.0-only
-- Esteria controller setup for ConsolePort, bundled with the Esteria Android app.
--
-- In its ConsolePort controller layout the app sends one fixed key per controller button. They are
-- WoWpadX's default keys with the Xbox layout's shoulders and triggers:
--   A F11, B F10, X F12, Y F9; D-pad up F1, right F2, down F3, left F4; Back F5, Start F6;
--   LB F7, RB F8; LT Shift, RT Ctrl; L3 and R3 are the left and right mouse buttons;
--   the left stick sends W, A, S and D, and the right stick moves the mouse.
-- (io.github.russianranger.esteria.core.input.GameInputRouter, Layout.CONSOLEPORT.)
--
-- The first time ConsolePort starts, this gives it that calibration and its Xbox controller, so
-- ConsolePort's controller choice and calibration wizard are not needed, and a character without
-- ConsolePort bindings gets the Xbox defaults. Once applied it changes nothing, so ConsolePort's own
-- settings stay as you set them; /esteriacontroller applies it again at the next /reload.
--
-- It must run before ConsolePort reads its settings, at ConsolePort's ADDON_LOADED. The client loads
-- AddOns in name order and calls a frame's events in the order the frames registered, which is why
-- this folder's name sorts before ConsolePort's.

local VERSION = 1
local MARKER = 'esteriaControllerSetup'
local KEYS = {
	CP_R_UP = 'F9', CP_R_RIGHT = 'F10', CP_R_DOWN = 'F11', CP_R_LEFT = 'F12',
	CP_L_UP = 'F1', CP_L_RIGHT = 'F2', CP_L_DOWN = 'F3', CP_L_LEFT = 'F4',
	CP_X_LEFT = 'F5', CP_X_RIGHT = 'F6',
	CP_T1 = 'F7', CP_T2 = 'F8',
}

local function copy(value)
	if type(value) ~= 'table' then return value end
	local result = {}
	for key, item in pairs(value) do result[key] = copy(item) end
	return result
end

local function preset()
	local data = ConsolePort and ConsolePort.GetData and ConsolePort:GetData()
	return type(data) == 'table' and type(data.Controllers) == 'table' and data.Controllers.XBOX or nil
end

local function configure(settings, xbox)
	if type(xbox.Settings) == 'table' then
		for key, value in pairs(xbox.Settings) do settings[key] = copy(value) end
	end
	settings.type = 'XBOX'
	settings.calibration = copy(KEYS)
	settings.skipGuideBtn = true      -- the handheld's Home button belongs to Android
	settings.skipCP_T3, settings.skipCP_T4, settings.skipCP_T5, settings.skipCP_T6 = true, true, true, true
	settings.stickRadialType = 2      -- eight-way movement from W, A, S and D
	settings.stickRadialLocal = false
	settings.newController = nil
	settings[MARKER] = VERSION
end

-- Returns whether it changed ConsolePort's settings.
local function apply()
	local xbox = preset()
	if not xbox then return false end
	local changed = false
	if type(ConsolePortSettings) ~= 'table' then
		ConsolePortSettings = ConsolePort.GetDefaultAddonSettings and ConsolePort:GetDefaultAddonSettings() or {}
		configure(ConsolePortSettings, xbox)
		changed = true
	elseif ConsolePortSettings[MARKER] ~= VERSION then
		configure(ConsolePortSettings, xbox)
		changed = true
	end
	-- ConsolePort would offer these defaults in a popup; it files a flat set under the character's spec.
	if ConsolePortSettings.type == 'XBOX' and ConsolePortBindingSet == nil and type(xbox.Bindings) == 'table' then
		ConsolePortBindingSet = copy(xbox.Bindings)
		changed = true
	end
	return changed
end

SLASH_ESTERIACONTROLLER1 = '/esteriacontroller'
SlashCmdList.ESTERIACONTROLLER = function()
	if type(ConsolePortSettings) == 'table' then ConsolePortSettings[MARKER] = nil end
	print('|cffffe00a[Esteria]|r The controller setup for ConsolePort applies again at the next /reload.')
end

if IsAddOnLoaded('ConsolePort') then
	-- Another AddOn loaded ConsolePort first, so it has read its settings already.
	if apply() then
		print('|cffffe00a[Esteria]|r ConsolePort is set up for this controller from the next /reload.')
	end
else
	local frame = CreateFrame('Frame')
	frame:RegisterEvent('ADDON_LOADED')
	frame:SetScript('OnEvent', function(self, _, name)
		if name ~= 'ConsolePort' then return end
		self:UnregisterEvent('ADDON_LOADED')
		apply()
	end)
end
