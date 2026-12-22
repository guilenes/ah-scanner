# ah-scanner (part 1)

Hourly WoW Forever auction house scanner: builds price history, estimates sales,
alerts on underpriced listings, and exports Data.lua for the in-game addon.

## Setup
1. Create an API client at https://develop.battle.net/access/clients (any name and redirect URL).
2. Copy config.example.properties to config.properties and fill in client.id / client.secret.
3. Build (Java 17+, Maven): `mvn package` -> target/ah-scanner.jar
4. List your auction houses: `java -jar target/ah-scanner.jar houses`, then put your house id(s) in house.ids.
5. Run: `java -jar target/ah-scanner.jar` (or `once` for a single scan).

Leave it running: deals only appear after history.min.snapshots snapshots (24 by default, about a day).

## Files
- BlizzardClient: OAuth + Forever endpoints (/data/wow/ruleset/{id}/auctions/...). Not officially documented:
  if Blizzard changes them, fix the paths there.
- Collector: per-item stats (min, average of cheapest 15%) and sale estimates (diff between snapshots).
- Database: SQLite (snapshots, item_prices, live_listings, sales, alerts).
- DealFinder: price <= deal.ratio * market value, enough sales/day, profit after AH cut >= minimum.
- Notifier: console + Discord webhook. Each listing is alerted once.
- LuaExporter: writes FlipScoutData for the addon.

## Notes
- Prices are in copper (1g = 10000).
- Sales are estimates: the API shows listings, not sales.
- Items are shown by id with a Wowhead link (the Forever item API lacks many names).
