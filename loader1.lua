--!strict
-- Zero-cache loader for AetherUI (resolves latest commit SHA from GitHub atom feed when available).

local repo = "test"
local ok, body = pcall(function()
	local bust = tostring(os.time()) .. "_" .. tostring(math.random(100000, 999999))
	return game:HttpGet("https://github.com/xxsocrxx/" .. repo .. "/commits/main.atom?t=" .. bust, true)
end)
local sha = ok and type(body) == "string" and string.match(body, "Commit/([0-9a-f]+)") or nil
local ref = (sha and #sha >= 7) and sha or "main"
_G.__AetherSHA = (ref ~= "main") and ref or nil

local loaderBust = tostring(os.time()) .. "_" .. tostring(math.random(100000, 999999))
loadstring(game:HttpGet("https://raw.githubusercontent.com/xxsocrxx/" .. repo .. "/" .. ref .. "/loader1.lua?t=" .. loaderBust, true))()
