-- SPDX-License-Identifier: GPL-3.0-only
-- Controller scrolling for the Hero Advancement panel (ClasslessWildcard), bundled with the Esteria
-- Android app.
--
-- ConsolePort's interface cursor already walks the panel with the D-pad: the panel closes with
-- Escape, so ConsolePort lists it. Its class rail scrolls only with a mouse wheel, though, and holds
-- twelve of its rows at a time, so the classes below (Necromancer and the other imported classes)
-- could not be reached without touch. With ConsolePort loaded:
--   * the cursor reaching the rail's last (first) visible row scrolls the rail one row down (up),
--     so the D-pad walks the whole list;
--   * the rail has scroll buttons where ConsolePort looks for them, so ConsolePort's scroll modifier
--     (LT) with D-pad up or down scrolls it, as it scrolls other lists.
-- Nothing here changes the panel for a mouse or touch.

local PANEL = 'ClasslessWildcardFrame'
local rail, watching, lastNode, since = nil, false, nil, 0

-- The rail: the panel's wheel-scrolled frame whose children are the class rows.
local function findRail(parent, depth)
	for _, child in ipairs({ parent:GetChildren() }) do
		if child:IsMouseWheelEnabled() and child:GetScript('OnMouseWheel') and not child:IsObjectType('ScrollFrame') then
			for _, row in ipairs({ child:GetChildren() }) do
				if row.classId then return child end
			end
		end
		if depth < 3 then
			local found = findRail(child, depth + 1)
			if found then return found end
		end
	end
end

local function wheel(delta)
	local script = rail and rail:GetScript('OnMouseWheel')
	if script then script(rail, delta) end
end

-- The first and last visible row and the last row of the list, by the rows' places in it.
local function extent()
	local first, last, final
	for _, row in ipairs({ rail:GetChildren() }) do
		if row.classId and row.listed and type(row.slot) == 'number' then
			if not final or row.slot > final then final = row.slot end
			if row:IsShown() then
				if not first or row.slot < first then first = row.slot end
				if not last or row.slot > last then last = row.slot end
			end
		end
	end
	return first, last, final
end

-- The cursor reached a row at the rail's edge: bring the next row into view and keep the cursor on
-- the row it chose, which the scroll moved.
local function follow(node)
	if not node or not rail or node:GetParent() ~= rail or not node.classId or type(node.slot) ~= 'number' then return end
	local first, last, final = extent()
	if not first then return end
	local delta
	if node.slot == last and last < final then delta = -1
	elseif node.slot == first and first > 1 then delta = 1 end
	if not delta then return end
	wheel(delta)
	if node:IsShown() and ConsolePort.SetCurrentNode then ConsolePort:SetCurrentNode(node) end
end

local watcher = CreateFrame('Frame')
watcher:Hide()
watcher:SetScript('OnUpdate', function(_, elapsed)
	since = since + elapsed
	if since < 0.05 then return end
	since = 0
	local node = ConsolePort.GetCurrentNode and ConsolePort:GetCurrentNode()
	if node ~= lastNode then
		lastNode = node
		follow(node)
	end
end)

-- ConsolePort takes a wheel-scrolled frame's first Slider child's children as its scroll up and
-- down buttons. These are invisible, take no mouse, and only turn the wheel.
local function addScrollButtons()
	local bar = CreateFrame('Slider', 'EsteriaHeroAdvancementRailBar', rail)
	bar:SetWidth(1); bar:SetHeight(1)
	bar:SetPoint('TOPRIGHT', rail, 'TOPRIGHT', 0, 0)
	bar:SetAlpha(0)
	bar:EnableMouse(false)
	for index, delta in ipairs({ 1, -1 }) do
		local button = CreateFrame('Button', index == 1 and 'EsteriaHeroAdvancementRailUp' or 'EsteriaHeroAdvancementRailDown', bar)
		button:SetWidth(1); button:SetHeight(1)
		button:SetPoint('CENTER', bar, 'CENTER', 0, 0)
		button:EnableMouse(false)
		button:SetScript('OnClick', function() wheel(delta) end)
	end
end

local function attach()
	if watching or not ConsolePort or not ConsolePort.GetCurrentNode then return watching end
	local panel = _G[PANEL]
	if type(panel) ~= 'table' or not panel.GetChildren then return false end
	rail = findRail(panel, 0)
	if not rail then return false end
	addScrollButtons()
	panel:HookScript('OnShow', function() lastNode = nil; since = 0; watcher:Show() end)
	panel:HookScript('OnHide', function() watcher:Hide() end)
	if panel:IsShown() then watcher:Show() end
	watching = true
	return true
end

-- Every AddOn loaded at startup has made its frames by PLAYER_LOGIN; one loaded later is caught by
-- its ADDON_LOADED.
local loggedIn = false
local events = CreateFrame('Frame')
events:RegisterEvent('PLAYER_LOGIN')
events:RegisterEvent('ADDON_LOADED')
events:SetScript('OnEvent', function(self, event, name)
	if event == 'PLAYER_LOGIN' then loggedIn = true
	elseif name ~= 'ClasslessWildcard' and name ~= 'ConsolePort' then return end
	if loggedIn and attach() then
		self:UnregisterEvent('PLAYER_LOGIN')
		self:UnregisterEvent('ADDON_LOADED')
	end
end)
