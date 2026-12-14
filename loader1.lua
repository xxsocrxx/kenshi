--!strict
-- Zero-cache loader for AetherUI (targets xxsocrxx/kenshi and loads src/AetherUI.luau).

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
assert(okSrc, "AetherUI loader failed to fetch src/AetherUI.luau: " .. tostring(source))

local chunk, compileErr = loadstring(source)
assert(type(chunk) == "function", "AetherUI loader compile error: " .. tostring(compileErr))

local AetherUI = chunk()
_G.AetherUI = AetherUI
return AetherUI
