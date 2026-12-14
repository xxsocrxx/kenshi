--!strict
-- AetherUI: Rayfield-inspired Roblox Luau UI library with horizontal sub-tabs,
-- responsive PC/Mobile sizing, and zero-cache remote/module loading helpers.

local Players = game:GetService("Players")
local TweenService = game:GetService("TweenService")
local UserInputService = game:GetService("UserInputService")

export type OptionList = { string }

export type WindowConfig = {
	Title: string?,
	Subtitle: string?,
	AccentColor: Color3?,
	CacheBustKey: string?,
	Parent: Instance?,
	ToggleKey: Enum.KeyCode?,
}

export type TabConfig = {
	Title: string,
	Icon: string?,
}

export type SubTabConfig = {
	Title: string,
}

export type DropdownConfig = {
	Title: string,
	Options: OptionList,
	MultiSelect: boolean?,
	Default: string | OptionList?,
	Placeholder: string?,
	Callback: ((any) -> ())?,
}

export type ToggleConfig = {
	Title: string,
	Description: string?,
	Default: boolean?,
	Callback: ((boolean) -> ())?,
}

export type ButtonConfig = {
	Title: string,
	Description: string?,
	Callback: (() -> ())?,
}

export type SliderConfig = {
	Title: string,
	Min: number,
	Max: number,
	Default: number?,
	Step: number?,
	Suffix: string?,
	Callback: ((number) -> ())?,
}

export type DropdownController = {
	SetOptions: (self: DropdownController, options: OptionList, newDefault: (string | OptionList)?) -> (),
	SetValue: (self: DropdownController, value: string | OptionList) -> (),
	GetValue: (self: DropdownController) -> any,
}

export type ToggleController = {
	Set: (self: ToggleController, state: boolean) -> (),
	Get: (self: ToggleController) -> boolean,
}

export type SliderController = {
	Set: (self: SliderController, value: number) -> (),
	Get: (self: SliderController) -> number,
}

export type SubTabController = {
	AddButton: (self: SubTabController, config: ButtonConfig) -> TextButton,
	AddToggle: (self: SubTabController, config: ToggleConfig) -> ToggleController,
	AddSlider: (self: SubTabController, config: SliderConfig) -> SliderController,
	AddDropdown: (self: SubTabController, config: DropdownConfig) -> DropdownController,
	AddLabel: (self: SubTabController, text: string) -> TextLabel,
}

export type TabController = {
	AddSubTab: (self: TabController, config: SubTabConfig) -> SubTabController,
	Select: (self: TabController) -> (),
}

export type WindowController = {
	CreateTab: (self: WindowController, config: TabConfig) -> TabController,
	SetVisible: (self: WindowController, visible: boolean) -> (),
	Destroy: (self: WindowController) -> (),
	BustCacheUrl: (self: WindowController, url: string) -> string,
	FetchRemoteScript: (self: WindowController, url: string) -> (boolean, string),
	ExecuteRemoteScript: (self: WindowController, url: string, envTable: { [any]: any }?) -> (boolean, any),
}

local AetherUI = {}
AetherUI.Version = "1.0.0-zero-cache"

local THEME = {
	BgMain = Color3.fromRGB(16, 19, 26),
	BgTopBar = Color3.fromRGB(22, 26, 35),
	BgSidebar = Color3.fromRGB(19, 23, 31),
	BgSubBar = Color3.fromRGB(24, 29, 39),
	BgCard = Color3.fromRGB(27, 32, 43),
	BgPopup = Color3.fromRGB(21, 25, 34),
	BgInput = Color3.fromRGB(14, 17, 23),
	Stroke = Color3.fromRGB(45, 53, 70),
	Accent = Color3.fromRGB(99, 132, 255),
	AccentSoft = Color3.fromRGB(39, 52, 94),
	Success = Color3.fromRGB(56, 196, 132),
	TextPrimary = Color3.fromRGB(241, 245, 252),
	TextSecondary = Color3.fromRGB(158, 169, 190),
	TextMuted = Color3.fromRGB(108, 118, 139),
}

local TWEEN_FAST = TweenInfo.new(0.14, Enum.EasingStyle.Quad, Enum.EasingDirection.Out)

local nonceCounter = 0
local function nextZeroCacheToken(customKey: string?): string
	nonceCounter += 1
	local clockPart = string.format("%.6f", os.clock()):gsub("%.", "")
	local timePart = tostring(os.time())
	local randPart = tostring(math.random(100000, 999999))
	local prefix = if customKey and customKey ~= "" then customKey .. "_" else ""
	return prefix .. timePart .. "_" .. clockPart .. "_" .. tostring(nonceCounter) .. "_" .. randPart
end

local function appendNoCacheQuery(url: string, customKey: string?): string
	local sep = if string.find(url, "?", 1, true) then "&" else "?"
	local token = nextZeroCacheToken(customKey)
	return url .. sep .. "_nocache=" .. token .. "&ts=" .. tostring(os.time()) .. "&r=" .. tostring(nonceCounter)
end

function AetherUI.BustCacheUrl(url: string, customKey: string?): string
	return appendNoCacheQuery(url, customKey)
end

function AetherUI.FetchRemoteScript(url: string, customKey: string?): (boolean, string)
	local freshUrl = appendNoCacheQuery(url, customKey)
	local ok, result = pcall(function()
		return game:HttpGet(freshUrl, true)
	end)
	if not ok then
		ok, result = pcall(function()
			return game:HttpGet(freshUrl)
		end)
	end
	if not ok or type(result) ~= "string" then
		return false, tostring(result)
	end
	return true, result
end

function AetherUI.ExecuteRemoteScript(url: string, customKey: string?, envTable: { [any]: any }?): (boolean, any)
	local okFetch, sourceOrErr = AetherUI.FetchRemoteScript(url, customKey)
	if not okFetch then
		return false, sourceOrErr
	end
	local compiled, compileErr = loadstring(sourceOrErr)
	if type(compiled) ~= "function" then
		return false, tostring(compileErr)
	end
	if envTable then
		pcall(function()
			setfenv(compiled, envTable)
		end)
	end
	local okRun, runResult = pcall(compiled)
	if not okRun then
		return false, tostring(runResult)
	end
	return true, runResult
end

local function addCorner(inst: GuiObject, radius: number): UICorner
	local corner = Instance.new("UICorner")
	corner.CornerRadius = UDim.new(0, radius)
	corner.Parent = inst
	return corner
end

local function addStroke(inst: GuiObject, color: Color3, thickness: number?, transparency: number?): UIStroke
	local stroke = Instance.new("UIStroke")
	stroke.Color = color
	stroke.Thickness = thickness or 1
	stroke.Transparency = transparency or 0
	stroke.ApplyStrokeMode = Enum.ApplyStrokeMode.Border
	stroke.Parent = inst
	return stroke
end

local function addPadding(inst: GuiObject, top: number, bottom: number, left: number, right: number): UIPadding
	local pad = Instance.new("UIPadding")
	pad.PaddingTop = UDim.new(0, top)
	pad.PaddingBottom = UDim.new(0, bottom)
	pad.PaddingLeft = UDim.new(0, left)
	pad.PaddingRight = UDim.new(0, right)
	pad.Parent = inst
	return pad
end

local function getDefaultGuiParent(explicitParent: Instance?): Instance
	if explicitParent then
		return explicitParent
	end
	local okCore, coreGui = pcall(function()
		return game:GetService("CoreGui")
	end)
	if okCore and coreGui then
		local testFolder = Instance.new("Folder")
		local okTest = pcall(function()
			testFolder.Parent = coreGui
			testFolder:Destroy()
		end)
		if okTest then
			return coreGui
		end
	end
	local player = Players.LocalPlayer
	if player then
		return player:WaitForChild("PlayerGui")
	end
	return workspace
end

local function makeDraggable(dragHandle: GuiObject, targetFrame: GuiObject, connections: { RBXScriptConnection })
	local dragging = false
	local dragStart: Vector2? = nil
	local startPos: UDim2? = nil

	table.insert(connections, dragHandle.InputBegan:Connect(function(input: InputObject)
		if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then
			dragging = true
			dragStart = input.Position
			startPos = targetFrame.Position
		end
	end))

	table.insert(connections, dragHandle.InputEnded:Connect(function(input: InputObject)
		if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then
			dragging = false
		end
	end))

	table.insert(connections, UserInputService.InputChanged:Connect(function(input: InputObject)
		if not dragging or not dragStart or not startPos then
			return
		end
		if input.UserInputType == Enum.UserInputType.MouseMovement or input.UserInputType == Enum.UserInputType.Touch then
			local delta = input.Position - dragStart
			targetFrame.Position = UDim2.new(
				startPos.X.Scale,
				startPos.X.Offset + delta.X,
				startPos.Y.Scale,
				startPos.Y.Offset + delta.Y
			)
		end
	end))
end

function AetherUI.CreateWindow(config: WindowConfig?): WindowController
	local cfg: WindowConfig = config or {}
	local accent = cfg.AccentColor or THEME.Accent
	local cacheKey = cfg.CacheBustKey or "aether_nocache"
	local toggleKey = cfg.ToggleKey or Enum.KeyCode.RightShift
	local connections: { RBXScriptConnection } = {}

	local guiParent = getDefaultGuiParent(cfg.Parent)
	local uniqueGuiName = "AetherUI_" .. nextZeroCacheToken(cacheKey)

	local screenGui = Instance.new("ScreenGui")
	screenGui.Name = uniqueGuiName
	screenGui.ResetOnSpawn = false
	screenGui.ZIndexBehavior = Enum.ZIndexBehavior.Sibling
	screenGui.IgnoreGuiInset = true
	screenGui.Parent = guiParent

	local popupLayer = Instance.new("Frame")
	popupLayer.Name = "PopupLayer"
	popupLayer.Size = UDim2.fromScale(1, 1)
	popupLayer.BackgroundTransparency = 1
	popupLayer.ZIndex = 50
	popupLayer.Parent = screenGui

	local popupDismissBackdrop = Instance.new("TextButton")
	popupDismissBackdrop.Name = "PopupBackdrop"
	popupDismissBackdrop.Size = UDim2.fromScale(1, 1)
	popupDismissBackdrop.BackgroundTransparency = 1
	popupDismissBackdrop.Text = ""
	popupDismissBackdrop.Visible = false
	popupDismissBackdrop.ZIndex = 45
	popupDismissBackdrop.Parent = popupLayer

	local activePopup: Frame? = nil
	local function closeActivePopup()
		if activePopup then
			activePopup.Visible = false
			activePopup = nil
		end
		popupDismissBackdrop.Visible = false
	end

	table.insert(connections, popupDismissBackdrop.MouseButton1Click:Connect(closeActivePopup))

	local mainFrame = Instance.new("Frame")
	mainFrame.Name = "MainWindow"
	mainFrame.AnchorPoint = Vector2.new(0.5, 0.5)
	mainFrame.Position = UDim2.fromScale(0.5, 0.5)
	mainFrame.Size = UDim2.fromOffset(690, 440)
	mainFrame.BackgroundColor3 = THEME.BgMain
	mainFrame.BorderSizePixel = 0
	mainFrame.ClipsDescendants = true
	mainFrame.ZIndex = 10
	mainFrame.Parent = screenGui
	addCorner(mainFrame, 12)
	addStroke(mainFrame, THEME.Stroke, 1, 0.15)

	local sizeConstraint = Instance.new("UISizeConstraint")
	sizeConstraint.MinSize = Vector2.new(310, 260)
	sizeConstraint.MaxSize = Vector2.new(960, 680)
	sizeConstraint.Parent = mainFrame

	local mainScale = Instance.new("UIScale")
	mainScale.Scale = 1
	mainScale.Parent = mainFrame

	local mobileToggleBtn = Instance.new("TextButton")
	mobileToggleBtn.Name = "MobileToggle"
	mobileToggleBtn.AnchorPoint = Vector2.new(1, 0)
	mobileToggleBtn.Position = UDim2.new(1, -14, 0, 14)
	mobileToggleBtn.Size = UDim2.fromOffset(44, 44)
	mobileToggleBtn.BackgroundColor3 = THEME.BgTopBar
	mobileToggleBtn.TextColor3 = THEME.TextPrimary
	mobileToggleBtn.Font = Enum.Font.GothamBold
	mobileToggleBtn.TextSize = 14
	mobileToggleBtn.Text = "UI"
	mobileToggleBtn.Visible = false
	mobileToggleBtn.ZIndex = 60
	mobileToggleBtn.Parent = screenGui
	addCorner(mobileToggleBtn, 10)
	addStroke(mobileToggleBtn, accent, 1.2, 0.1)

	local function applyResponsiveLayout()
		local viewport = workspace.CurrentCamera and workspace.CurrentCamera.ViewportSize or Vector2.new(1366, 768)
		local width = viewport.X
		local height = viewport.Y
		local isCompact = width < 720 or UserInputService.TouchEnabled

		mobileToggleBtn.Visible = UserInputService.TouchEnabled or width < 640

		if isCompact then
			local targetW = math.clamp(width - 24, 300, 560)
			local targetH = math.clamp(height - 32, 260, 460)
			mainFrame.Size = UDim2.fromOffset(targetW, targetH)
			mainScale.Scale = 1
		else
			local targetW = math.clamp(math.floor(width * 0.56), 620, 780)
			local targetH = math.clamp(math.floor(height * 0.64), 410, 520)
			mainFrame.Size = UDim2.fromOffset(targetW, targetH)
			mainScale.Scale = if width < 1024 then math.clamp(width / 1024, 0.85, 1) else 1
		end
	end

	applyResponsiveLayout()
	if workspace.CurrentCamera then
		table.insert(connections, workspace.CurrentCamera:GetPropertyChangedSignal("ViewportSize"):Connect(applyResponsiveLayout))
	end
	table.insert(connections, workspace:GetPropertyChangedSignal("CurrentCamera"):Connect(function()
		applyResponsiveLayout()
		if workspace.CurrentCamera then
			table.insert(connections, workspace.CurrentCamera:GetPropertyChangedSignal("ViewportSize"):Connect(applyResponsiveLayout))
		end
	end))

	local topBar = Instance.new("Frame")
	topBar.Name = "TopBar"
	topBar.Size = UDim2.new(1, 0, 0, 44)
	topBar.BackgroundColor3 = THEME.BgTopBar
	topBar.BorderSizePixel = 0
	topBar.ZIndex = 12
	topBar.Parent = mainFrame

	local topDivider = Instance.new("Frame")
	topDivider.Size = UDim2.new(1, 0, 0, 1)
	topDivider.Position = UDim2.new(0, 0, 1, -1)
	topDivider.BackgroundColor3 = THEME.Stroke
	topDivider.BorderSizePixel = 0
	topDivider.ZIndex = 13
	topDivider.Parent = topBar

	local accentDot = Instance.new("Frame")
	accentDot.Size = UDim2.fromOffset(10, 10)
	accentDot.Position = UDim2.new(0, 14, 0.5, -5)
	accentDot.BackgroundColor3 = accent
	accentDot.BorderSizePixel = 0
	accentDot.ZIndex = 14
	accentDot.Parent = topBar
	addCorner(accentDot, 5)

	local titleLabel = Instance.new("TextLabel")
	titleLabel.Name = "Title"
	titleLabel.Position = UDim2.new(0, 32, 0, 4)
	titleLabel.Size = UDim2.new(0.65, -32, 0, 20)
	titleLabel.BackgroundTransparency = 1
	titleLabel.Text = cfg.Title or "Aether UI"
	titleLabel.TextColor3 = THEME.TextPrimary
	titleLabel.Font = Enum.Font.GothamBold
	titleLabel.TextSize = 14
	titleLabel.TextXAlignment = Enum.TextXAlignment.Left
	titleLabel.TextTruncate = Enum.TextTruncate.AtEnd
	titleLabel.ZIndex = 14
	titleLabel.Parent = topBar

	local subtitleLabel = Instance.new("TextLabel")
	subtitleLabel.Name = "Subtitle"
	subtitleLabel.Position = UDim2.new(0, 32, 0, 22)
	subtitleLabel.Size = UDim2.new(0.65, -32, 0, 16)
	subtitleLabel.BackgroundTransparency = 1
	subtitleLabel.Text = cfg.Subtitle or "Zero-Cache Modern Interface"
	subtitleLabel.TextColor3 = THEME.TextSecondary
	subtitleLabel.Font = Enum.Font.Gotham
	subtitleLabel.TextSize = 11
	subtitleLabel.TextXAlignment = Enum.TextXAlignment.Left
	subtitleLabel.TextTruncate = Enum.TextTruncate.AtEnd
	subtitleLabel.ZIndex = 14
	subtitleLabel.Parent = topBar

	local minBtn = Instance.new("TextButton")
	minBtn.Name = "MinimizeBtn"
	minBtn.AnchorPoint = Vector2.new(1, 0.5)
	minBtn.Position = UDim2.new(1, -44, 0.5, 0)
	minBtn.Size = UDim2.fromOffset(26, 26)
	minBtn.BackgroundColor3 = THEME.BgCard
	minBtn.TextColor3 = THEME.TextSecondary
	minBtn.Font = Enum.Font.GothamBold
	minBtn.TextSize = 14
	minBtn.Text = "-"
	minBtn.AutoButtonColor = false
	minBtn.ZIndex = 14
	minBtn.Parent = topBar
	addCorner(minBtn, 6)
	addStroke(minBtn, THEME.Stroke, 1, 0.3)

	local closeBtn = Instance.new("TextButton")
	closeBtn.Name = "CloseBtn"
	closeBtn.AnchorPoint = Vector2.new(1, 0.5)
	closeBtn.Position = UDim2.new(1, -12, 0.5, 0)
	closeBtn.Size = UDim2.fromOffset(26, 26)
	closeBtn.BackgroundColor3 = THEME.BgCard
	closeBtn.TextColor3 = THEME.TextSecondary
	closeBtn.Font = Enum.Font.GothamBold
	closeBtn.TextSize = 13
	closeBtn.Text = "X"
	closeBtn.AutoButtonColor = false
	closeBtn.ZIndex = 14
	closeBtn.Parent = topBar
	addCorner(closeBtn, 6)
	addStroke(closeBtn, THEME.Stroke, 1, 0.3)

	makeDraggable(topBar, mainFrame, connections)

	local bodyFrame = Instance.new("Frame")
	bodyFrame.Name = "Body"
	bodyFrame.Position = UDim2.new(0, 0, 0, 44)
	bodyFrame.Size = UDim2.new(1, 0, 1, -44)
	bodyFrame.BackgroundTransparency = 1
	bodyFrame.ZIndex = 11
	bodyFrame.Parent = mainFrame

	local sidebarWidth = 152
	local sidebar = Instance.new("Frame")
	sidebar.Name = "MainTabSidebar"
	sidebar.Size = UDim2.new(0, sidebarWidth, 1, 0)
	sidebar.BackgroundColor3 = THEME.BgSidebar
	sidebar.BorderSizePixel = 0
	sidebar.ZIndex = 12
	sidebar.Parent = bodyFrame

	local sidebarDivider = Instance.new("Frame")
	sidebarDivider.Size = UDim2.new(0, 1, 1, 0)
	sidebarDivider.Position = UDim2.new(1, -1, 0, 0)
	sidebarDivider.BackgroundColor3 = THEME.Stroke
	sidebarDivider.BorderSizePixel = 0
	sidebarDivider.ZIndex = 13
	sidebarDivider.Parent = sidebar

	local mainTabList = Instance.new("ScrollingFrame")
	mainTabList.Name = "MainTabList"
	mainTabList.Size = UDim2.new(1, -1, 1, 0)
	mainTabList.BackgroundTransparency = 1
	mainTabList.ScrollBarThickness = 3
	mainTabList.ScrollBarImageColor3 = accent
	mainTabList.CanvasSize = UDim2.fromOffset(0, 0)
	mainTabList.AutomaticCanvasSize = Enum.AutomaticSize.Y
	mainTabList.ZIndex = 13
	mainTabList.Parent = sidebar
	addPadding(mainTabList, 8, 8, 8, 8)

	local mainTabLayout = Instance.new("UIListLayout")
	mainTabLayout.SortOrder = Enum.SortOrder.LayoutOrder
	mainTabLayout.Padding = UDim.new(0, 5)
	mainTabLayout.Parent = mainTabList

	local workspaceArea = Instance.new("Frame")
	workspaceArea.Name = "WorkspaceArea"
	workspaceArea.Position = UDim2.new(0, sidebarWidth, 0, 0)
	workspaceArea.Size = UDim2.new(1, -sidebarWidth, 1, 0)
	workspaceArea.BackgroundTransparency = 1
	workspaceArea.ZIndex = 12
	workspaceArea.Parent = bodyFrame

	-- Horizontal Sub-Bar (berjajar ke samping, bukan ke bawah)
	local subBarContainer = Instance.new("Frame")
	subBarContainer.Name = "HorizontalSubBar"
	subBarContainer.Size = UDim2.new(1, 0, 0, 38)
	subBarContainer.BackgroundColor3 = THEME.BgSubBar
	subBarContainer.BorderSizePixel = 0
	subBarContainer.ZIndex = 13
	subBarContainer.Parent = workspaceArea

	local subBarDivider = Instance.new("Frame")
	subBarDivider.Size = UDim2.new(1, 0, 0, 1)
	subBarDivider.Position = UDim2.new(0, 0, 1, -1)
	subBarDivider.BackgroundColor3 = THEME.Stroke
	subBarDivider.BorderSizePixel = 0
	subBarDivider.ZIndex = 14
	subBarDivider.Parent = subBarContainer

	local subTabScroll = Instance.new("ScrollingFrame")
	subTabScroll.Name = "SubTabRow"
	subTabScroll.Size = UDim2.new(1, 0, 1, -1)
	subTabScroll.BackgroundTransparency = 1
	subTabScroll.ScrollBarThickness = 2
	subTabScroll.ScrollBarImageColor3 = accent
	subTabScroll.ScrollingDirection = Enum.ScrollingDirection.X
	subTabScroll.CanvasSize = UDim2.fromOffset(0, 0)
	subTabScroll.AutomaticCanvasSize = Enum.AutomaticSize.X
	subTabScroll.ZIndex = 14
	subTabScroll.Parent = subBarContainer
	addPadding(subTabScroll, 5, 5, 8, 8)

	local subTabRowLayout = Instance.new("UIListLayout")
	subTabRowLayout.FillDirection = Enum.FillDirection.Horizontal
	subTabRowLayout.SortOrder = Enum.SortOrder.LayoutOrder
	subTabRowLayout.VerticalAlignment = Enum.VerticalAlignment.Center
	subTabRowLayout.Padding = UDim.new(0, 6)
	subTabRowLayout.Parent = subTabScroll

	local contentHost = Instance.new("Frame")
	contentHost.Name = "ContentHost"
	contentHost.Position = UDim2.new(0, 0, 0, 38)
	contentHost.Size = UDim2.new(1, 0, 1, -38)
	contentHost.BackgroundTransparency = 1
	contentHost.ZIndex = 12
	contentHost.Parent = workspaceArea

	local minimized = false
	minBtn.MouseButton1Click:Connect(function()
		closeActivePopup()
		minimized = not minimized
		bodyFrame.Visible = not minimized
		minBtn.Text = if minimized then "+" else "-"
		if minimized then
			mainFrame.Size = UDim2.fromOffset(mainFrame.Size.X.Offset, 44)
		else
			applyResponsiveLayout()
		end
	end)

	local function setVisible(state: boolean)
		closeActivePopup()
		mainFrame.Visible = state
	end

	closeBtn.MouseButton1Click:Connect(function()
		setVisible(false)
	end)

	mobileToggleBtn.MouseButton1Click:Connect(function()
		setVisible(not mainFrame.Visible)
	end)

	table.insert(connections, UserInputService.InputBegan:Connect(function(input: InputObject, gameProcessed: boolean)
		if gameProcessed then
			return
		end
		if input.KeyCode == toggleKey then
			setVisible(not mainFrame.Visible)
		end
	end))

	local tabs: { [number]: {
		Button: TextButton,
		SubContainer: Frame,
		SubTabs: { [number]: {
			Button: TextButton,
			Page: ScrollingFrame,
		} },
		ActiveSubIndex: number,
		Select: () -> (),
		SelectSub: (idx: number) -> (),
	} } = {}

	local activeTabIndex: number? = nil

	local function activateTab(index: number)
		local tabEntry = tabs[index]
		if not tabEntry then
			return
		end
		closeActivePopup()
		activeTabIndex = index

		for idx, entry in pairs(tabs) do
			local selected = (idx == index)
			TweenService:Create(entry.Button, TWEEN_FAST, {
				BackgroundColor3 = if selected then accent else THEME.BgCard,
				TextColor3 = if selected then THEME.TextPrimary else THEME.TextSecondary,
			}):Play()
			entry.SubContainer.Visible = selected
		end

		if #tabEntry.SubTabs > 0 then
			local subIdx = if tabEntry.ActiveSubIndex > 0 then tabEntry.ActiveSubIndex else 1
			tabEntry.SelectSub(subIdx)
		end
	end

	local function createCard(parent: Instance, height: number): Frame
		local card = Instance.new("Frame")
		card.Size = UDim2.new(1, 0, 0, height)
		card.BackgroundColor3 = THEME.BgCard
		card.BorderSizePixel = 0
		card.ZIndex = 15
		card.Parent = parent
		addCorner(card, 8)
		addStroke(card, THEME.Stroke, 1, 0.25)
		return card
	end

	local function openDropdownPopup(anchor: GuiObject, options: OptionList, multiSelect: boolean, selectedSet: { [string]: boolean }, onCommit: () -> ())
		closeActivePopup()

		local popup = Instance.new("Frame")
		popup.Name = "DropdownPopup"
		popup.BackgroundColor3 = THEME.BgPopup
		popup.BorderSizePixel = 0
		popup.ZIndex = 55
		popup.Parent = popupLayer
		addCorner(popup, 8)
		addStroke(popup, accent, 1.2, 0.1)

		local itemHeight = 30
		local maxListHeight = 180
		local totalOptionsHeight = math.max(itemHeight, #options * itemHeight)
		local listHeight = math.min(totalOptionsHeight, maxListHeight)
		local popupWidth = math.clamp(anchor.AbsoluteSize.X, 180, 320)
		local popupHeight = listHeight + 12

		local screenSize = workspace.CurrentCamera and workspace.CurrentCamera.ViewportSize or Vector2.new(1366, 768)
		local posX = math.clamp(anchor.AbsolutePosition.X + anchor.AbsoluteSize.X - popupWidth, 8, screenSize.X - popupWidth - 8)
		local belowY = anchor.AbsolutePosition.Y + anchor.AbsoluteSize.Y + 6
		local posY = if belowY + popupHeight <= screenSize.Y - 8
			then belowY
			else math.max(8, anchor.AbsolutePosition.Y - popupHeight - 6)

		popup.Position = UDim2.fromOffset(posX, posY)
		popup.Size = UDim2.fromOffset(popupWidth, popupHeight)

		local listScroll = Instance.new("ScrollingFrame")
		listScroll.Size = UDim2.new(1, 0, 1, 0)
		listScroll.BackgroundTransparency = 1
		listScroll.ScrollBarThickness = 3
		listScroll.ScrollBarImageColor3 = accent
		listScroll.CanvasSize = UDim2.fromOffset(0, 0)
		listScroll.AutomaticCanvasSize = Enum.AutomaticSize.Y
		listScroll.ZIndex = 56
		listScroll.Parent = popup
		addPadding(listScroll, 6, 6, 6, 6)

		local layout = Instance.new("UIListLayout")
		layout.SortOrder = Enum.SortOrder.LayoutOrder
		layout.Padding = UDim.new(0, 4)
		layout.Parent = listScroll

		local function refreshOptionRows()
			for _, child in ipairs(listScroll:GetChildren()) do
				if child:IsA("TextButton") then
					child:Destroy()
				end
			end

			for i, opt in ipairs(options) do
				local isSelected = selectedSet[opt] == true
				local rowBtn = Instance.new("TextButton")
				rowBtn.Name = "Option_" .. tostring(i)
				rowBtn.Size = UDim2.new(1, 0, 0, 26)
				rowBtn.BackgroundColor3 = if isSelected then THEME.AccentSoft else THEME.BgCard
				rowBtn.TextColor3 = if isSelected then THEME.TextPrimary else THEME.TextSecondary
				rowBtn.Font = if isSelected then Enum.Font.GothamBold else Enum.Font.Gotham
				rowBtn.TextSize = 12
				rowBtn.TextXAlignment = Enum.TextXAlignment.Left
				rowBtn.Text = (if multiSelect then (if isSelected then "[x] " else "[ ] ") else (if isSelected then "> " else "  ")) .. opt
				rowBtn.AutoButtonColor = false
				rowBtn.ZIndex = 57
				rowBtn.Parent = listScroll
				addCorner(rowBtn, 6)
				addPadding(rowBtn, 0, 0, 8, 8)
				addStroke(rowBtn, if isSelected then accent else THEME.Stroke, 1, 0.35)

				rowBtn.MouseButton1Click:Connect(function()
					if multiSelect then
						selectedSet[opt] = not (selectedSet[opt] == true)
						refreshOptionRows()
						onCommit()
					else
						table.clear(selectedSet)
						selectedSet[opt] = true
						onCommit()
						closeActivePopup()
					end
				end)
			end
		end

		refreshOptionRows()
		activePopup = popup
		popupDismissBackdrop.Visible = true
	end

	local function createSubTabApi(page: ScrollingFrame): SubTabController
		local subApi: SubTabController = {} :: SubTabController

		function subApi:AddLabel(text: string): TextLabel
			local lbl = Instance.new("TextLabel")
			lbl.Size = UDim2.new(1, 0, 0, 22)
			lbl.BackgroundTransparency = 1
			lbl.Text = text
			lbl.TextColor3 = THEME.TextSecondary
			lbl.Font = Enum.Font.GothamBold
			lbl.TextSize = 12
			lbl.TextXAlignment = Enum.TextXAlignment.Left
			lbl.ZIndex = 15
			lbl.Parent = page
			return lbl
		end

		function subApi:AddButton(btnCfg: ButtonConfig): TextButton
			local card = createCard(page, 40)
			local titleLbl = Instance.new("TextLabel")
			titleLbl.Position = UDim2.new(0, 12, 0, 0)
			titleLbl.Size = UDim2.new(0.62, -12, 1, 0)
			titleLbl.BackgroundTransparency = 1
			titleLbl.Text = btnCfg.Title
			titleLbl.TextColor3 = THEME.TextPrimary
			titleLbl.Font = Enum.Font.GothamMedium
			titleLbl.TextSize = 13
			titleLbl.TextXAlignment = Enum.TextXAlignment.Left
			titleLbl.TextTruncate = Enum.TextTruncate.AtEnd
			titleLbl.ZIndex = 16
			titleLbl.Parent = card

			local actionBtn = Instance.new("TextButton")
			actionBtn.AnchorPoint = Vector2.new(1, 0.5)
			actionBtn.Position = UDim2.new(1, -10, 0.5, 0)
			actionBtn.Size = UDim2.fromOffset(88, 26)
			actionBtn.BackgroundColor3 = accent
			actionBtn.TextColor3 = THEME.TextPrimary
			actionBtn.Font = Enum.Font.GothamBold
			actionBtn.TextSize = 12
			actionBtn.Text = "Run"
			actionBtn.AutoButtonColor = false
			actionBtn.ZIndex = 16
			actionBtn.Parent = card
			addCorner(actionBtn, 6)

			actionBtn.MouseButton1Click:Connect(function()
				TweenService:Create(actionBtn, TWEEN_FAST, { BackgroundColor3 = THEME.Success }):Play()
				task.delay(0.16, function()
					if actionBtn and actionBtn.Parent then
						TweenService:Create(actionBtn, TWEEN_FAST, { BackgroundColor3 = accent }):Play()
					end
				end)
				if btnCfg.Callback then
					btnCfg.Callback()
				end
			end)

			return actionBtn
		end

		function subApi:AddToggle(tglCfg: ToggleConfig): ToggleController
			local state = tglCfg.Default == true
			local card = createCard(page, 40)

			local lbl = Instance.new("TextLabel")
			lbl.Position = UDim2.new(0, 12, 0, 0)
			lbl.Size = UDim2.new(0.72, -12, 1, 0)
			lbl.BackgroundTransparency = 1
			lbl.Text = tglCfg.Title
			lbl.TextColor3 = THEME.TextPrimary
			lbl.Font = Enum.Font.GothamMedium
			lbl.TextSize = 13
			lbl.TextXAlignment = Enum.TextXAlignment.Left
			lbl.TextTruncate = Enum.TextTruncate.AtEnd
			lbl.ZIndex = 16
			lbl.Parent = card

			local pill = Instance.new("TextButton")
			pill.AnchorPoint = Vector2.new(1, 0.5)
			pill.Position = UDim2.new(1, -10, 0.5, 0)
			pill.Size = UDim2.fromOffset(44, 24)
			pill.Text = ""
			pill.AutoButtonColor = false
			pill.ZIndex = 16
			pill.Parent = card
			addCorner(pill, 12)

			local knob = Instance.new("Frame")
			knob.Size = UDim2.fromOffset(18, 18)
			knob.ZIndex = 17
			knob.Parent = pill
			addCorner(knob, 9)

			local function renderState(fireCallback: boolean)
				TweenService:Create(pill, TWEEN_FAST, {
					BackgroundColor3 = if state then accent else THEME.BgInput,
				}):Play()
				TweenService:Create(knob, TWEEN_FAST, {
					Position = if state then UDim2.new(1, -21, 0.5, -9) else UDim2.new(0, 3, 0.5, -9),
				}):Play()
				if fireCallback and tglCfg.Callback then
					tglCfg.Callback(state)
				end
			end

			renderState(false)

			pill.MouseButton1Click:Connect(function()
				state = not state
				renderState(true)
			end)

			local ctrl: ToggleController = {} :: ToggleController
			function ctrl:Set(newVal: boolean)
				state = newVal == true
				renderState(true)
			end
			function ctrl:Get(): boolean
				return state
			end
			return ctrl
		end

		function subApi:AddSlider(sldCfg: SliderConfig): SliderController
			local minVal = sldCfg.Min
			local maxVal = sldCfg.Max
			local step = sldCfg.Step or 1
			local suffix = sldCfg.Suffix or ""
			local currentVal = math.clamp(sldCfg.Default or minVal, minVal, maxVal)

			local card = createCard(page, 52)
			local titleLbl = Instance.new("TextLabel")
			titleLbl.Position = UDim2.new(0, 12, 0, 6)
			titleLbl.Size = UDim2.new(0.65, -12, 0, 18)
			titleLbl.BackgroundTransparency = 1
			titleLbl.Text = sldCfg.Title
			titleLbl.TextColor3 = THEME.TextPrimary
			titleLbl.Font = Enum.Font.GothamMedium
			titleLbl.TextSize = 13
			titleLbl.TextXAlignment = Enum.TextXAlignment.Left
			titleLbl.ZIndex = 16
			titleLbl.Parent = card

			local valLbl = Instance.new("TextLabel")
			valLbl.AnchorPoint = Vector2.new(1, 0)
			valLbl.Position = UDim2.new(1, -12, 0, 6)
			valLbl.Size = UDim2.new(0.32, 0, 0, 18)
			valLbl.BackgroundTransparency = 1
			valLbl.TextColor3 = accent
			valLbl.Font = Enum.Font.GothamBold
			valLbl.TextSize = 12
			valLbl.TextXAlignment = Enum.TextXAlignment.Right
			valLbl.ZIndex = 16
			valLbl.Parent = card

			local track = Instance.new("Frame")
			track.Position = UDim2.new(0, 12, 0, 32)
			track.Size = UDim2.new(1, -24, 0, 8)
			track.BackgroundColor3 = THEME.BgInput
			track.BorderSizePixel = 0
			track.ZIndex = 16
			track.Parent = card
			addCorner(track, 4)

			local fill = Instance.new("Frame")
			fill.Size = UDim2.new(0, 0, 1, 0)
			fill.BackgroundColor3 = accent
			fill.BorderSizePixel = 0
			fill.ZIndex = 17
			fill.Parent = track
			addCorner(fill, 4)

			local function quantize(raw: number): number
				local snapped = math.floor((raw - minVal) / step + 0.5) * step + minVal
				return math.clamp(tonumber(string.format("%.4f", snapped)) or minVal, minVal, maxVal)
			end

			local function updateVisual(fireCallback: boolean)
				local ratio = if maxVal > minVal then (currentVal - minVal) / (maxVal - minVal) else 0
				fill.Size = UDim2.new(math.clamp(ratio, 0, 1), 0, 1, 0)
				valLbl.Text = tostring(currentVal) .. suffix
				if fireCallback and sldCfg.Callback then
					sldCfg.Callback(currentVal)
				end
			end

			updateVisual(false)

			local sliding = false
			local function setFromScreenX(screenX: number)
				local absX = track.AbsolutePosition.X
				local absW = math.max(1, track.AbsoluteSize.X)
				local alpha = math.clamp((screenX - absX) / absW, 0, 1)
				currentVal = quantize(minVal + alpha * (maxVal - minVal))
				updateVisual(true)
			end

			track.InputBegan:Connect(function(input: InputObject)
				if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then
					sliding = true
					setFromScreenX(input.Position.X)
				end
			end)
			table.insert(connections, UserInputService.InputEnded:Connect(function(input: InputObject)
				if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then
					sliding = false
				end
			end))
			table.insert(connections, UserInputService.InputChanged:Connect(function(input: InputObject)
				if sliding and (input.UserInputType == Enum.UserInputType.MouseMovement or input.UserInputType == Enum.UserInputType.Touch) then
					setFromScreenX(input.Position.X)
				end
			end))

			local ctrl: SliderController = {} :: SliderController
			function ctrl:Set(value: number)
				currentVal = quantize(value)
				updateVisual(true)
			end
			function ctrl:Get(): number
				return currentVal
			end
			return ctrl
		end

		function subApi:AddDropdown(ddCfg: DropdownConfig): DropdownController
			local multiSelect = ddCfg.MultiSelect == true
			local options: OptionList = table.clone(ddCfg.Options or {})
			local selectedSet: { [string]: boolean } = {}
			local placeholder = ddCfg.Placeholder or (if multiSelect then "Select options..." else "Select option...")

			local function applyDefault(defValue: (string | OptionList)?)
				table.clear(selectedSet)
				if type(defValue) == "string" then
					if defValue ~= "" then
						selectedSet[defValue] = true
					end
				elseif type(defValue) == "table" then
					for _, item in ipairs(defValue) do
						if type(item) == "string" and item ~= "" then
							selectedSet[item] = true
							if not multiSelect then
								break
							end
						end
					end
				end
			end

			applyDefault(ddCfg.Default)

			local card = createCard(page, 42)
			local titleLbl = Instance.new("TextLabel")
			titleLbl.Position = UDim2.new(0, 12, 0, 0)
			titleLbl.Size = UDim2.new(0.45, -12, 1, 0)
			titleLbl.BackgroundTransparency = 1
			titleLbl.Text = ddCfg.Title
			titleLbl.TextColor3 = THEME.TextPrimary
			titleLbl.Font = Enum.Font.GothamMedium
			titleLbl.TextSize = 13
			titleLbl.TextXAlignment = Enum.TextXAlignment.Left
			titleLbl.TextTruncate = Enum.TextTruncate.AtEnd
			titleLbl.ZIndex = 16
			titleLbl.Parent = card

			local selectorBtn = Instance.new("TextButton")
			selectorBtn.AnchorPoint = Vector2.new(1, 0.5)
			selectorBtn.Position = UDim2.new(1, -10, 0.5, 0)
			selectorBtn.Size = UDim2.new(0.52, -6, 0, 28)
			selectorBtn.BackgroundColor3 = THEME.BgInput
			selectorBtn.TextColor3 = THEME.TextPrimary
			selectorBtn.Font = Enum.Font.Gotham
			selectorBtn.TextSize = 12
			selectorBtn.TextXAlignment = Enum.TextXAlignment.Left
			selectorBtn.TextTruncate = Enum.TextTruncate.AtEnd
			selectorBtn.AutoButtonColor = false
			selectorBtn.ZIndex = 16
			selectorBtn.Parent = card
			addCorner(selectorBtn, 6)
			addStroke(selectorBtn, THEME.Stroke, 1, 0.25)
			addPadding(selectorBtn, 0, 0, 8, 8)

			local function getSelectedArray(): OptionList
				local chosen: OptionList = {}
				for _, opt in ipairs(options) do
					if selectedSet[opt] then
						table.insert(chosen, opt)
					end
				end
				return chosen
			end

			local function updateButtonLabel()
				local chosen = getSelectedArray()
				if #chosen == 0 then
					selectorBtn.Text = placeholder .. " v"
					selectorBtn.TextColor3 = THEME.TextMuted
				elseif multiSelect then
					selectorBtn.Text = table.concat(chosen, ", ") .. " v"
					selectorBtn.TextColor3 = THEME.TextPrimary
				else
					selectorBtn.Text = chosen[1] .. " v"
					selectorBtn.TextColor3 = THEME.TextPrimary
				end
			end

			local function emitValue()
				if not ddCfg.Callback then
					return
				end
				if multiSelect then
					ddCfg.Callback(getSelectedArray())
				else
					local chosen = getSelectedArray()
					ddCfg.Callback(chosen[1])
				end
			end

			updateButtonLabel()

			selectorBtn.MouseButton1Click:Connect(function()
				openDropdownPopup(selectorBtn, options, multiSelect, selectedSet, function()
					updateButtonLabel()
					emitValue()
				end)
			end)

			local ctrl: DropdownController = {} :: DropdownController
			function ctrl:SetOptions(newOptions: OptionList, newDefault: (string | OptionList)?)
				options = table.clone(newOptions)
				if newDefault ~= nil then
					applyDefault(newDefault)
				end
				updateButtonLabel()
			end
			function ctrl:SetValue(value: string | OptionList)
				applyDefault(value)
				updateButtonLabel()
				emitValue()
			end
			function ctrl:GetValue(): any
				if multiSelect then
					return getSelectedArray()
				end
				local chosen = getSelectedArray()
				return chosen[1]
			end
			return ctrl
		end

		return subApi
	end

	local winApi: WindowController = {} :: WindowController

	function winApi:CreateTab(tabCfg: TabConfig): TabController
		local index = #tabs + 1

		local tabBtn = Instance.new("TextButton")
		tabBtn.Name = "MainTab_" .. tostring(index)
		tabBtn.Size = UDim2.new(1, 0, 0, 34)
		tabBtn.BackgroundColor3 = THEME.BgCard
		tabBtn.TextColor3 = THEME.TextSecondary
		tabBtn.Font = Enum.Font.GothamBold
		tabBtn.TextSize = 12
		tabBtn.TextXAlignment = Enum.TextXAlignment.Left
		tabBtn.Text = tabCfg.Title
		tabBtn.TextTruncate = Enum.TextTruncate.AtEnd
		tabBtn.AutoButtonColor = false
		tabBtn.ZIndex = 14
		tabBtn.Parent = mainTabList
		addCorner(tabBtn, 7)
		addPadding(tabBtn, 0, 0, 10, 8)
		addStroke(tabBtn, THEME.Stroke, 1, 0.35)

		local subContainer = Instance.new("Frame")
		subContainer.Name = "SubTabsFor_" .. tostring(index)
		subContainer.Size = UDim2.fromScale(1, 1)
		subContainer.BackgroundTransparency = 1
		subContainer.Visible = false
		subContainer.ZIndex = 14
		subContainer.Parent = subTabScroll

		local subLayout = Instance.new("UIListLayout")
		subLayout.FillDirection = Enum.FillDirection.Horizontal
		subLayout.SortOrder = Enum.SortOrder.LayoutOrder
		subLayout.VerticalAlignment = Enum.VerticalAlignment.Center
		subLayout.Padding = UDim.new(0, 6)
		subLayout.Parent = subContainer

		local entry = {
			Button = tabBtn,
			SubContainer = subContainer,
			SubTabs = {},
			ActiveSubIndex = 1,
			Select = function()
				activateTab(index)
			end,
			SelectSub = function(subIdx: number) end,
		}

		entry.SelectSub = function(subIdx: number)
			local subEntry = entry.SubTabs[subIdx]
			if not subEntry then
				return
			end
			closeActivePopup()
			entry.ActiveSubIndex = subIdx

			for sIdx, sItem in ipairs(entry.SubTabs) do
				local isCurrent = (sIdx == subIdx)
				TweenService:Create(sItem.Button, TWEEN_FAST, {
					BackgroundColor3 = if isCurrent then accent else THEME.BgCard,
					TextColor3 = if isCurrent then THEME.TextPrimary else THEME.TextSecondary,
				}):Play()
				sItem.Page.Visible = isCurrent
			end
		end

		tabBtn.MouseButton1Click:Connect(function()
			activateTab(index)
		end)

		tabs[index] = entry

		if activeTabIndex == nil then
			activateTab(index)
		end

		local tabController: TabController = {} :: TabController

		function tabController:Select()
			activateTab(index)
		end

		function tabController:AddSubTab(subCfg: SubTabConfig): SubTabController
			local subIndex = #entry.SubTabs + 1

			local subBtn = Instance.new("TextButton")
			subBtn.Name = "SubTab_" .. tostring(subIndex)
			subBtn.AutomaticSize = Enum.AutomaticSize.X
			subBtn.Size = UDim2.fromOffset(0, 26)
			subBtn.BackgroundColor3 = THEME.BgCard
			subBtn.TextColor3 = THEME.TextSecondary
			subBtn.Font = Enum.Font.GothamMedium
			subBtn.TextSize = 12
			subBtn.Text = subCfg.Title
			subBtn.AutoButtonColor = false
			subBtn.ZIndex = 15
			subBtn.Parent = subContainer
			addCorner(subBtn, 6)
			addPadding(subBtn, 0, 0, 12, 12)
			addStroke(subBtn, THEME.Stroke, 1, 0.35)

			local page = Instance.new("ScrollingFrame")
			page.Name = "Page_" .. tostring(index) .. "_" .. tostring(subIndex)
			page.Size = UDim2.fromScale(1, 1)
			page.BackgroundTransparency = 1
			page.ScrollBarThickness = 4
			page.ScrollBarImageColor3 = accent
			page.CanvasSize = UDim2.fromOffset(0, 0)
			page.AutomaticCanvasSize = Enum.AutomaticSize.Y
			page.Visible = false
			page.ZIndex = 14
			page.Parent = contentHost
			addPadding(page, 10, 12, 10, 10)

			local pageLayout = Instance.new("UIListLayout")
			pageLayout.SortOrder = Enum.SortOrder.LayoutOrder
			pageLayout.Padding = UDim.new(0, 8)
			pageLayout.Parent = page

			table.insert(entry.SubTabs, {
				Button = subBtn,
				Page = page,
			})

			subBtn.MouseButton1Click:Connect(function()
				if activeTabIndex ~= index then
					activateTab(index)
				end
				entry.SelectSub(subIndex)
			end)

			if activeTabIndex == index and #entry.SubTabs == 1 then
				entry.SelectSub(1)
			end

			return createSubTabApi(page)
		end

		return tabController
	end

	function winApi:SetVisible(visible: boolean)
		setVisible(visible)
	end

	function winApi:Destroy()
		closeActivePopup()
		for _, conn in ipairs(connections) do
			pcall(function()
				conn:Disconnect()
			end)
		end
		table.clear(connections)
		if screenGui then
			pcall(function()
				screenGui:Destroy()
			end)
		end
	end

	function winApi:BustCacheUrl(url: string): string
		return AetherUI.BustCacheUrl(url, cacheKey)
	end

	function winApi:FetchRemoteScript(url: string): (boolean, string)
		return AetherUI.FetchRemoteScript(url, cacheKey)
	end

	function winApi:ExecuteRemoteScript(url: string, envTable: { [any]: any }?): (boolean, any)
		return AetherUI.ExecuteRemoteScript(url, cacheKey, envTable)
	end

	return winApi
end

return AetherUI
