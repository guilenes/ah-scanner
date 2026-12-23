-- FlipScout: spots underpriced auctions using the prices exported by ah-scanner (Data.lua).
-- Two sources, both only while the auction house is open:
--   Full scan : C_AuctionHouse.ReplicateItems(), the whole AH, at most once every 15 min (account-wide).
--   Watch     : searches the most valuable items one by one, about one search every 1.5 s.
-- It never buys. Clicking a deal opens that item in the normal AH window; you buy there yourself.

local FS = CreateFrame("Frame")
local DEFAULTS = { house = nil, minProfit = 20, ratio = nil, watchSize = 40, watchInterval = 1.5, sound = true,
                   myWatch = {}, myWatchEvery = 20 }
local FULL_SCAN_COOLDOWN = 15 * 60
local MAX_ROWS = 12
local MAX_LOG = 1000
local MAX_SCANS = 16      -- full-scan summaries kept for ah-scanner to import

local ahOpen = false
local deals = {}          -- key -> deal
local seen = {}           -- keys already announced (sound once)
local scanPending = false
local watchTicker, watchList, watchIndex = nil, {}, 1
local watched = {}        -- itemID -> true for the current watch list
local myLast = {}         -- itemID -> GetTime() of the last search of a personal watch item
local ui
local pendingNames = {}   -- itemID -> true: name asked from the server, saved when it arrives

-- ---------- helpers ----------

local function msg(text) print("|cff33ff99FlipScout|r " .. text) end

local function money(c)
  c = math.floor(c or 0)
  if GetMoneyString then return GetMoneyString(c, true) end
  return string.format("%dg %ds", math.floor(c / 10000), math.floor(c / 100) % 100)
end

local function itemName(itemID)
  local get = (C_Item and C_Item.GetItemInfo) or GetItemInfo
  local name, link = get(itemID)
  return name, link
end

-- Saves the item's name and details for ah-scanner's dashboard. Returns false if the client
-- doesn't have the item cached yet. Info string fields, "^"-separated:
-- quality^itemLevel^requiredLevel^classID^subclassID^type^subtype^equipSlot^stackSize^vendorSellPrice^bindType^isReagent^iconFileID
local function saveItemInfo(itemID)
  local get = (C_Item and C_Item.GetItemInfo) or GetItemInfo
  local name, _, quality, ilvl, minLevel, itype, isub, stack, equipLoc, tex, sell, classID, subclassID, bind, _, _, reagent = get(itemID)
  if not name then return false end
  FlipScoutLog = FlipScoutLog or {}
  FlipScoutLog.names = FlipScoutLog.names or {}
  FlipScoutLog.info = FlipScoutLog.info or {}
  FlipScoutLog.names[itemID] = name
  FlipScoutLog.info[itemID] = table.concat({ quality or -1, ilvl or 0, minLevel or 0, classID or -1, subclassID or -1,
    (itype or ""):gsub("%^", ""), (isub or ""):gsub("%^", ""), equipLoc or "", stack or 1, sell or 0, bind or 0,
    reagent and 1 or 0, tex or 0 }, "^")
  return true
end

local function houseData()
  local d = FlipScoutData
  if type(d) ~= "table" or type(d.houses) ~= "table" then return nil end
  if FlipScoutDB.house then return d.houses[FlipScoutDB.house], FlipScoutDB.house end
  local only, onlyId, n = nil, nil, 0
  for id, t in pairs(d.houses) do n = n + 1; only, onlyId = t, id end
  if n == 1 then return only, onlyId end
  return nil
end

local function ratio() return FlipScoutDB.ratio or (FlipScoutData and FlipScoutData.ratio) or 0.6 end
local function cut() return (FlipScoutData and FlipScoutData.cut) or 0.05 end

local function log(d)
  FlipScoutLog = FlipScoutLog or {}
  FlipScoutLog.deals = FlipScoutLog.deals or {}
  local l = FlipScoutLog.deals
  l[#l + 1] = { t = time(), i = d.itemID, u = d.unit, q = d.qty, src = d.source }
  while #l > MAX_LOG do table.remove(l, 1) end
end

-- ---------- deal rules (same as ah-scanner) ----------

local function evaluate(itemID, unit, qty, auctionID, source)
  local t = houseData()
  if not t or not itemID or not unit or unit <= 0 or not qty or qty <= 0 then return end
  local v = t[itemID]
  if not v then return end
  if unit > v.m * ratio() then return end
  local profit = math.floor((v.m * (1 - cut()) - unit) * qty)
  if profit < FlipScoutDB.minProfit * 10000 then return end
  local key = auctionID and ("a" .. auctionID) or (itemID .. ":" .. unit .. ":" .. qty)
  local d = { key = key, itemID = itemID, unit = unit, qty = qty, m = v.m, s = v.s,
              profit = profit, source = source, time = time() }
  deals[key] = d
  if not seen[key] then
    seen[key] = true
    log(d)
    if FlipScoutDB.sound and SOUNDKIT then PlaySound(SOUNDKIT.RAID_WARNING) end
  end
end

-- Personal watch list: with a max price, any listing at or under it is a deal;
-- without one, the normal rules apply (needs a price in Data.lua).
local function evaluateMine(itemID, unit, qty, auctionID)
  local mine = FlipScoutDB.myWatch[itemID]
  if not mine or not mine.max then return evaluate(itemID, unit, qty, auctionID, "watch") end
  if unit > mine.max then return end
  local v = (houseData() or {})[itemID]
  local key = auctionID and ("a" .. auctionID) or (itemID .. ":" .. unit .. ":" .. qty)
  local d = { key = key, itemID = itemID, unit = unit, qty = qty, m = v and v.m, s = v and v.s,
              profit = v and math.floor((v.m * (1 - cut()) - unit) * qty) or 0, source = "mine", time = time() }
  deals[key] = d
  if not seen[key] then
    seen[key] = true
    log(d)
    if FlipScoutDB.sound and SOUNDKIT then PlaySound(SOUNDKIT.RAID_WARNING) end
  end
end

-- Highest unit price that can still be a deal for this item (results are sorted, so we stop there).
local function priceLimit(itemID)
  local v = (houseData() or {})[itemID]
  local limit = v and v.m * ratio() or 0
  local mine = FlipScoutDB.myWatch[itemID]
  if mine and mine.max and mine.max > limit then limit = mine.max end
  return limit
end

local function clearItem(itemID)
  for k, d in pairs(deals) do if d.itemID == itemID then deals[k] = nil end end
end

-- ---------- window ----------

local function sortedDeals()
  local list = {}
  for _, d in pairs(deals) do list[#list + 1] = d end
  table.sort(list, function(a, b) return a.profit > b.profit end)
  return list
end

local function openInAH(itemID)
  if watchTicker then FS:StopWatch() end -- our searches would replace what the AH window shows
  local name = itemName(itemID)
  if not name then msg("Item info not loaded yet, click again."); return end
  local ok = pcall(function()
    AuctionHouseFrame.SearchBar:SetSearchText(name)
    AuctionHouseFrame.SearchBar:StartSearch()
  end)
  if not ok then msg("Search for: " .. name) end
end

local function refresh()
  if not ui then return end
  local _, houseId = houseData()
  local status
  if not FlipScoutData then
    status = "No Data.lua prices yet (run ah-scanner)."
  elseif not houseId then
    status = "Several houses in Data.lua: /fs house <id>"
  else
    local wait = (FlipScoutDB.lastFullScan or 0) + FULL_SCAN_COOLDOWN - time()
    status = string.format("House %d | full scan %s | watch %s", houseId,
      scanPending and "running..." or (wait > 0 and string.format("in %d:%02d", math.floor(wait / 60), wait % 60) or "ready"),
      watchTicker and ("on (" .. #watchList .. " + " .. (function() local n = 0; for _ in pairs(FlipScoutDB.myWatch) do n = n + 1 end; return n end)() .. " mine)") or "off")
  end
  ui.status:SetText(status)

  local list = sortedDeals()
  for i = 1, MAX_ROWS do
    local row, d = ui.rows[i], list[i]
    if d then
      local name, link = itemName(d.itemID)
      row.itemID = d.itemID
      local tag = d.source == "mine" and "|cffffd100[my list]|r " or ""
      if d.m then
        row.text:SetText(string.format("%s%s x%d  %s  (%d%%)  +%s  %.0f/day", tag,
          link or name or ("item " .. d.itemID), d.qty, money(d.unit),
          math.floor(d.unit / d.m * 100 + 0.5), money(d.profit), d.s or 0))
      else
        row.text:SetText(string.format("%s%s x%d  %s  (no market data)", tag,
          link or name or ("item " .. d.itemID), d.qty, money(d.unit)))
      end
      row:Show()
    else
      row:Hide()
    end
  end
  ui.empty:SetShown(#list == 0)
end

local function buildUI()
  local f = CreateFrame("Frame", "FlipScoutFrame", UIParent, "BasicFrameTemplateWithInset")
  f:SetSize(560, 74 + MAX_ROWS * 20)
  f:SetPoint("CENTER", 300, 0)
  f:SetMovable(true); f:EnableMouse(true); f:RegisterForDrag("LeftButton")
  f:SetScript("OnDragStart", f.StartMoving); f:SetScript("OnDragStop", f.StopMovingOrSizing)
  f:SetFrameStrata("HIGH")
  f.title = f:CreateFontString(nil, "OVERLAY", "GameFontHighlight")
  f.title:SetPoint("TOP", 0, -5); f.title:SetText("FlipScout")

  f.status = f:CreateFontString(nil, "OVERLAY", "GameFontNormalSmall")
  f.status:SetPoint("TOPLEFT", 12, -30)

  local scan = CreateFrame("Button", nil, f, "UIPanelButtonTemplate")
  scan:SetSize(90, 20); scan:SetPoint("TOPRIGHT", -110, -26); scan:SetText("Full scan")
  scan:SetScript("OnClick", function() FS:FullScan() end)
  local watch = CreateFrame("Button", nil, f, "UIPanelButtonTemplate")
  watch:SetSize(90, 20); watch:SetPoint("TOPRIGHT", -12, -26); watch:SetText("Watch")
  watch:SetScript("OnClick", function() FS:ToggleWatch() end)

  f.rows = {}
  for i = 1, MAX_ROWS do
    local row = CreateFrame("Button", nil, f)
    row:SetSize(536, 18); row:SetPoint("TOPLEFT", 12, -54 - (i - 1) * 20)
    row:SetHighlightTexture("Interface\\QuestFrame\\UI-QuestTitleHighlight", "ADD")
    row.text = row:CreateFontString(nil, "OVERLAY", "GameFontHighlightSmall")
    row.text:SetPoint("LEFT"); row.text:SetJustifyH("LEFT"); row.text:SetWidth(536)
    row:SetScript("OnClick", function(self) if self.itemID then openInAH(self.itemID) end end)
    row:Hide()
    f.rows[i] = row
  end
  f.empty = f:CreateFontString(nil, "OVERLAY", "GameFontDisableSmall")
  f.empty:SetPoint("TOP", 0, -80); f.empty:SetText("No deals yet. Click a line to open the item in the AH.")
  f:Hide()
  ui = f
end

-- ---------- full scan ----------

-- Saves a per-item summary of a full scan, same numbers as ah-scanner computes:
-- "time|house|itemID,min,market,quantity,listings;..." where market = average of the cheapest 15% of units.
-- ah-scanner imports these from the SavedVariables file after you log out or /reload.
local function saveScanSummary(byItem)
  local _, houseId = houseData()
  if not houseId then return end
  local parts = {}
  for itemID, ls in pairs(byItem) do
    table.sort(ls, function(a, b) return a[1] < b[1] end)
    local total = 0
    for _, l in ipairs(ls) do total = total + l[2] end
    local target = math.max(1, math.floor(total * 0.15 + 0.5))
    local taken, cost = 0, 0
    for _, l in ipairs(ls) do
      local take = math.min(l[2], target - taken)
      cost = cost + take * l[1]
      taken = taken + take
      if taken >= target then break end
    end
    parts[#parts + 1] = string.format("%d,%d,%d,%d,%d", itemID, ls[1][1], math.floor(cost / taken), total, #ls)
  end
  FlipScoutLog = FlipScoutLog or {}
  -- item names and details for the dashboard (ah-scanner only knows ids)
  FlipScoutLog.info = FlipScoutLog.info or {}
  for itemID in pairs(byItem) do
    if not FlipScoutLog.info[itemID] then
      if not saveItemInfo(itemID) and C_Item and C_Item.RequestLoadItemDataByID then
        pendingNames[itemID] = true
        C_Item.RequestLoadItemDataByID(itemID) -- answer comes as GET_ITEM_INFO_RECEIVED
      end
    end
  end
  FlipScoutLog.scans = FlipScoutLog.scans or {}
  local scans = FlipScoutLog.scans
  scans[#scans + 1] = time() .. "|" .. houseId .. "|" .. table.concat(parts, ";")
  while #scans > MAX_SCANS do table.remove(scans, 1) end
end

local function processReplicate()
  local n = C_AuctionHouse.GetNumReplicateItems()
  wipe(deals)
  local count = 0
  local byItem = {}
  for i = 0, n - 1 do
    local _, _, qty, _, _, _, _, _, _, buyout, _, _, _, _, _, _, itemID = C_AuctionHouse.GetReplicateItemInfo(i)
    if itemID and buyout and buyout > 0 and qty and qty > 0 then
      local unit = math.floor(buyout / qty)
      evaluate(itemID, unit, qty, nil, "scan")
      local l = byItem[itemID]
      if not l then l = {}; byItem[itemID] = l end
      l[#l + 1] = { unit, qty }
      count = count + 1
    end
  end
  saveScanSummary(byItem)
  scanPending = false
  local found = 0
  for _ in pairs(deals) do found = found + 1 end
  msg(string.format("Full scan: %d auctions checked, %d deal(s).", count, found))
  refresh()
end

function FS:FullScan()
  if not ahOpen then msg("Open the auction house first."); return end
  local wait = (FlipScoutDB.lastFullScan or 0) + FULL_SCAN_COOLDOWN - time()
  if wait > 0 then msg(string.format("Full scan available in %d:%02d.", math.floor(wait / 60), wait % 60)); return end
  scanPending = true
  FlipScoutDB.lastFullScan = time()
  C_AuctionHouse.ReplicateItems()
  msg("Full scan requested...")
  refresh()
end

-- ---------- watch mode ----------

local function buildWatchList()
  local t = houseData()
  wipe(watched)
  watchList, watchIndex = {}, 1
  if not t then return end
  for itemID, v in pairs(t) do watchList[#watchList + 1] = { id = itemID, score = v.m * (v.s or 0) } end
  table.sort(watchList, function(a, b) return a.score > b.score end)
  for i = #watchList, FlipScoutDB.watchSize + 1, -1 do watchList[i] = nil end
  for _, w in ipairs(watchList) do watched[w.id] = true end
  for id in pairs(FlipScoutDB.myWatch) do watched[id] = true end
end

-- Personal item whose last search is the oldest and at least myWatchEvery seconds ago.
local function dueMine()
  local now, best, bestT = GetTime(), nil, nil
  for id in pairs(FlipScoutDB.myWatch) do
    local t = myLast[id] or 0
    if now - t >= FlipScoutDB.myWatchEvery and (not bestT or t < bestT) then best, bestT = id, t end
  end
  return best
end

local function search(itemID)
  local key = C_AuctionHouse.MakeItemKey(itemID)
  C_AuctionHouse.SendSearchQuery(key, { { sortOrder = Enum.AuctionHouseSortOrder.Price, reverseSort = false } }, false)
end

local function watchStep()
  if not ahOpen then return end
  local mine = dueMine()
  if mine then
    myLast[mine] = GetTime()
    search(mine)
  elseif #watchList > 0 then
    local w = watchList[watchIndex]
    watchIndex = watchIndex % #watchList + 1
    search(w.id)
  end
end

function FS:StartWatch()
  if not ahOpen then msg("Open the auction house first."); return end
  buildWatchList()
  if #watchList == 0 and next(FlipScoutDB.myWatch) == nil then
    msg("Nothing to watch: no prices in Data.lua and your list is empty (/fs add).")
    return
  end
  watchTicker = C_Timer.NewTicker(FlipScoutDB.watchInterval, watchStep)
  msg("Watching " .. #watchList .. " items. Clicking a deal pauses it.")
  refresh()
end

function FS:StopWatch()
  if watchTicker then watchTicker:Cancel() end
  watchTicker = nil
  refresh()
end

function FS:ToggleWatch()
  if watchTicker then FS:StopWatch() else FS:StartWatch() end
end

local function onCommodityResults(itemID)
  if not watchTicker or not watched[itemID] then return end
  clearItem(itemID)
  local limit = priceLimit(itemID)
  for i = 1, math.min(C_AuctionHouse.GetNumCommoditySearchResults(itemID), 20) do
    local r = C_AuctionHouse.GetCommoditySearchResultInfo(itemID, i)
    if not r or r.unitPrice > limit then break end -- sorted by price: nothing cheaper after this
    if not r.containsOwnerItem then evaluateMine(itemID, r.unitPrice, r.quantity, r.auctionID) end
  end
  refresh()
end

local function onItemResults(itemKey)
  local itemID = itemKey and itemKey.itemID
  if not watchTicker or not itemID or not watched[itemID] then return end
  clearItem(itemID)
  for i = 1, math.min(C_AuctionHouse.GetNumItemSearchResults(itemKey), 20) do
    local r = C_AuctionHouse.GetItemSearchResultInfo(itemKey, i)
    if r and r.buyoutAmount and not r.containsOwnerItem then
      local qty = math.max(r.quantity or 1, 1)
      evaluateMine(itemID, math.floor(r.buyoutAmount / qty), qty, r.auctionID)
    end
  end
  refresh()
end

-- ---------- events ----------

FS:RegisterEvent("ADDON_LOADED")
FS:RegisterEvent("AUCTION_HOUSE_SHOW")
FS:RegisterEvent("AUCTION_HOUSE_CLOSED")
FS:RegisterEvent("REPLICATE_ITEM_LIST_UPDATE")
FS:RegisterEvent("COMMODITY_SEARCH_RESULTS_UPDATED")
FS:RegisterEvent("ITEM_SEARCH_RESULTS_UPDATED")
FS:RegisterEvent("GET_ITEM_INFO_RECEIVED")

FS:SetScript("OnEvent", function(_, event, ...)
  if event == "ADDON_LOADED" and ... == "FlipScout" then
    FlipScoutDB = FlipScoutDB or {}
    for k, v in pairs(DEFAULTS) do if FlipScoutDB[k] == nil then FlipScoutDB[k] = v end end
    buildUI()
    local t, id = houseData()
    if t then
      local n = 0; for _ in pairs(t) do n = n + 1 end
      local age = FlipScoutData.generated and math.floor((time() - FlipScoutData.generated) / 60) or -1
      msg(string.format("%d items priced for house %d (data %d min old). /fs for help.", n, id, age))
    else
      msg("No usable prices in Data.lua yet. /fs for help.")
    end
  elseif event == "AUCTION_HOUSE_SHOW" then
    ahOpen = true
    ui:Show(); refresh()
  elseif event == "AUCTION_HOUSE_CLOSED" then
    ahOpen = false
    FS:StopWatch(); scanPending = false
    ui:Hide()
  elseif event == "REPLICATE_ITEM_LIST_UPDATE" then
    if scanPending then
      scanPending = "processing"
      C_Timer.After(3, processReplicate) -- the event fires many times while data arrives
    end
  elseif event == "COMMODITY_SEARCH_RESULTS_UPDATED" then
    onCommodityResults(...)
  elseif event == "ITEM_SEARCH_RESULTS_UPDATED" then
    onItemResults(...)
  elseif event == "GET_ITEM_INFO_RECEIVED" then
    local itemID, ok = ...
    if itemID and pendingNames[itemID] then
      pendingNames[itemID] = nil
      if ok then saveItemInfo(itemID) end
    end
  end
end)

-- countdown in the status line
C_Timer.NewTicker(1, function() if ui and ui:IsShown() then refresh() end end)

-- ---------- slash commands ----------

SLASH_FLIPSCOUT1 = "/fs"
SLASH_FLIPSCOUT2 = "/flipscout"
SlashCmdList.FLIPSCOUT = function(input)
  local cmd, arg = (input or ""):match("^(%S*)%s*(.-)$")
  cmd = cmd:lower()
  if cmd == "" or cmd == "show" then
    if ui:IsShown() then ui:Hide() else ui:Show(); refresh() end
  elseif cmd == "scan" then FS:FullScan()
  elseif cmd == "watch" then FS:ToggleWatch()
  elseif cmd == "house" then FlipScoutDB.house = tonumber(arg); msg("House: " .. tostring(FlipScoutDB.house)); refresh()
  elseif cmd == "profit" then FlipScoutDB.minProfit = tonumber(arg) or FlipScoutDB.minProfit; msg("Min profit: " .. FlipScoutDB.minProfit .. "g")
  elseif cmd == "ratio" then FlipScoutDB.ratio = tonumber(arg); msg("Ratio: " .. ratio())
  elseif cmd == "size" then FlipScoutDB.watchSize = tonumber(arg) or FlipScoutDB.watchSize; msg("Watch list size: " .. FlipScoutDB.watchSize)
  elseif cmd == "sound" then FlipScoutDB.sound = not FlipScoutDB.sound; msg("Sound: " .. tostring(FlipScoutDB.sound))
  elseif cmd == "add" then
    local id = tonumber(arg:match("item:(%d+)") or arg:match("^(%d+)"))
    local maxGold = tonumber(arg:match("|r%s+([%d%.]+)%s*$") or arg:match("^%d+%s+([%d%.]+)%s*$"))
    if not id then msg("Usage: /fs add <shift-click item or item id> [max price in gold]"); return end
    FlipScoutDB.myWatch[id] = { max = maxGold and math.floor(maxGold * 10000) or nil }
    watched[id] = true
    local _, link = itemName(id)
    msg(string.format("Watching %s every %ds%s.", link or ("item " .. id), FlipScoutDB.myWatchEvery,
      maxGold and (" at or under " .. money(maxGold * 10000)) or " (normal deal rules)"))
    refresh()
  elseif cmd == "remove" then
    local id = tonumber(arg:match("item:(%d+)") or arg:match("^(%d+)"))
    if id and FlipScoutDB.myWatch[id] then FlipScoutDB.myWatch[id] = nil; clearItem(id); msg("Removed.") else msg("Not in your list.") end
    refresh()
  elseif cmd == "list" then
    if next(FlipScoutDB.myWatch) == nil then msg("Your list is empty. /fs add <item> [max gold]") end
    for id, w in pairs(FlipScoutDB.myWatch) do
      local _, link = itemName(id)
      msg(string.format("%s (id %d)%s", link or "?", id, w.max and (" max " .. money(w.max)) or ""))
    end
  elseif cmd == "every" then
    FlipScoutDB.myWatchEvery = math.max(5, tonumber(arg) or FlipScoutDB.myWatchEvery)
    msg("Your list is searched every " .. FlipScoutDB.myWatchEvery .. "s per item.")
  elseif cmd == "clear" then wipe(deals); refresh()
  elseif cmd == "version" then
    msg("Interface number: " .. select(4, GetBuildInfo()) .. " | C_AuctionHouse: " .. (C_AuctionHouse and "YES" or "NO"))
  else
    msg("/fs (window) | scan | watch | add <item> [max gold] | remove <item> | list | every <sec> | house <id> | profit <gold> | ratio <0-1> | size <n> | sound | clear | version")
  end
end
