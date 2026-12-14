--!strict
-- Zero-cache loader for AetherUI (targets xxsocrxx/kenshi, loads src/AetherUI.luau, and opens a default UI window).

local repo = "kenshi"
local owner = "xxsocrxx"
local nonce = tostring(os.time()) .. "_" .. string.format("%.6f", os.clock()):gsub("%.", "") .. "_" .. tostring(math.random(100000, 999999))

local function fetchNoCache(url: string): (boolean, string)
	local sep = if string.find(url, "?", 1, true) then "&" else "?"
	local bustUrl = url .. sep .. "_nocache=" .. nonce .. "&t=" .. tostring(os.time())
	local ok, res = pcall(function()
		return game:HttpGet(bustUrl, true)
	end)
	if not ok then
		ok, res = pcall(function()
			return game:HttpGet(bustUrl)
		end)
	end
	if not ok or type(res) ~= "string" then
		return false, tostring(res)
	end
	return true, res
end

local okAtom, body = fetchNoCache("https://github.com/" .. owner .. "/" .. repo .. "/commits/main.atom")
local sha = okAtom and string.match(body, "Commit/([0-9a-f]+)") or nil
local ref = (sha and #sha >= 7) and sha or "main"
_G.__AetherSHA = (ref ~= "main") and ref or nil

local okSrc, source = fetchNoCache("https://raw.githubusercontent.com/" .. owner .. "/" .. repo .. "/" .. ref .. "/src/AetherUI.luau")
if not okSrc then
	warn("[AetherUI Loader] Failed to fetch src/AetherUI.luau:", source)
	return nil
end

-- Strip `--!strict` in case an executor's Luau compiler rejects strict header in loadstring
local sanitizedSource = string.gsub(source, "^%-%-!strict%s*[\r\n]+", "")

local chunk, compileErr = loadstring(sanitizedSource)
if type(chunk) ~= "function" then
	warn("[AetherUI Loader] Compile error:", compileErr)
	return nil
end

local okRun, AetherUI = pcall(chunk)
if not okRun or type(AetherUI) ~= "table" then
	warn("[AetherUI Loader] Runtime error while evaluating AetherUI:", AetherUI)
	return nil
end

_G.AetherUI = AetherUI

-- Auto-open a default window when executed directly unless suppressed via _G.__AetherAutoOpen = false
if _G.__AetherAutoOpen ~= false and type(AetherUI.CreateWindow) == "function" then
	if _G.__AetherWindow and type(_G.__AetherWindow.Destroy) == "function" then
		pcall(function()
			_G.__AetherWindow:Destroy()
		end)
	end

	local win = AetherUI.CreateWindow({
		Title = "Kenshi Hub",
		Subtitle = "PC & Mobile • Zero-Cache",
		AccentColor = Color3.fromRGB(99, 132, 255),
		CacheBustKey = "kenshi_live",
		ToggleKey = Enum.KeyCode.RightShift,
	})
	_G.__AetherWindow = win

	local mainTab = win:CreateTab({ Title = "Main" })
	local subGeneral = mainTab:AddSubTab({ Title = "General" })
	local subCombat = mainTab:AddSubTab({ Title = "Combat" })
	local subVisuals = mainTab:AddSubTab({ Title = "Visuals" })

	subGeneral:AddLabel("Quick Controls")
	subGeneral:AddToggle({
		Title = "Auto Farm",
		Default = false,
		Callback = function(enabled: boolean)
			print("[Kenshi] Auto Farm:", enabled)
		end,
	})
	subGeneral:AddSlider({
		Title = "Walk Speed",
		Min = 16,
		Max = 120,
		Default = 16,
		Step = 2,
		Suffix = " st/s",
		Callback = function(val: number)
			print("[Kenshi] Walk Speed:", val)
		end,
	})

	subCombat:AddDropdown({
		Title = "Target Priority",
		Options = { "Nearest", "Lowest HP", "Highest Threat" },
		MultiSelect = false,
		Default = "Nearest",
		Callback = function(selected: string)
			print("[Kenshi] Target Priority:", selected)
		end,
	})

	subVisuals:AddDropdown({
		Title = "ESP Filters",
		Options = { "Players", "NPCs", "Chests", "Items" },
		MultiSelect = true,
		Default = { "Players" },
		Callback = function(selectedList: { string })
			print("[Kenshi] ESP Filters:", table.concat(selectedList, ", "))
		end,
	})
	subVisuals:AddButton({
		Title = "Test Action",
		Callback = function()
			print("[Kenshi] Test button clicked at:", os.clock())
		end,
	})
end

return AetherUI
