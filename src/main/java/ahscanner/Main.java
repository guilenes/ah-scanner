package ahscanner;

import ahscanner.Database.ItemStats;
import ahscanner.Database.ItemValue;
import ahscanner.Database.Sale;
import ahscanner.DealFinder.Deal;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Usage:
 *   java -jar ah-scanner.jar houses   list the auction houses of your ruleset
 *   java -jar ah-scanner.jar once     scan once and exit
 *   java -jar ah-scanner.jar          run forever, checking every poll.minutes
 *   java -jar ah-scanner.jar sync     no scanning: pull the database the GitHub workflow builds,
 *                                     add addon scans, write Data.lua and serve the dashboard
 */
public final class Main {
    private final Config cfg;
    private final BlizzardClient api;
    private final Database db;
    private final Notifier notifier;
    private final AddonImporter importer;
    /** Sales are only estimated between snapshots closer than this (the API updates hourly). */
    private static final long MAX_GAP_SEC = 150 * 60;

    private Main(Config cfg) throws Exception {
        this.cfg = cfg;
        this.api = new BlizzardClient(cfg);
        this.db = new Database(cfg.dbPath);
        this.notifier = new Notifier(cfg.discordWebhook);
        this.importer = new AddonImporter(cfg, db);
        int purged = db.purgeSalesAfterGaps(MAX_GAP_SEC);
        if (purged > 0) log("Removed " + purged + " sale estimates made across a gap in the history");
    }

    public static void main(String[] args) throws Exception {
        Config cfg = Config.load(Path.of(System.getProperty("config", "config.properties")));
        Main app = new Main(cfg);
        String mode = args.length > 0 ? args[0] : "run";
        switch (mode) {
            case "houses" -> app.listHouses();
            case "probe" -> app.probe(args.length > 1 ? Integer.parseInt(args[1]) : 13511);
            case "once" -> app.once();
            case "sync" -> { app.startWeb(); app.syncLoop(); }
            case "run" -> { app.startWeb(); app.loop(); }
            case "web" -> app.startWeb(); // dashboard only, no scanning
            default -> System.err.println("Unknown mode: " + mode + " (houses | probe | once | run | sync | web)");
        }
    }

    private void listHouses() throws Exception {
        JsonNode idx = api.houseIndex();
        System.out.println("Auction houses of ruleset " + cfg.rulesetId + ":");
        for (JsonNode h : idx.path("auctions")) {
            System.out.println("  id=" + h.path("id").asText() + "  " + h.path("name").asText(h.toString()));
        }
        if (!idx.path("auctions").elements().hasNext()) System.out.println(idx.toPrettyString());
    }

    /**
     * For every house: listing count and lowest price of one item, to work out
     * which house is yours by comparing with the in-game auction house.
     */
    private void probe(int itemId) throws Exception {
        System.out.println("Ruleset " + cfg.rulesetId + ", item " + itemId
                + " (https://www.wowhead.com/forever/item=" + itemId + ")");
        for (JsonNode h : api.houseIndex().path("auctions")) {
            int id = h.path("id").asInt(0);
            try {
                List<Listing> ls = api.fetchHouse(id).listings();
                long qty = 0, min = Long.MAX_VALUE;
                for (Listing l : ls) {
                    if (l.itemId() != itemId) continue;
                    qty += l.quantity();
                    min = Math.min(min, l.unitPrice());
                }
                System.out.printf("  id=%d  %-26s %7d listings | item: %s, %d for sale%n",
                        id, h.path("name").asText(), ls.size(),
                        qty == 0 ? "none" : "lowest " + DealFinder.money(min), qty);
            } catch (Exception e) {
                System.out.println("  id=" + id + "  error: " + e.getMessage());
            }
        }
    }

    /** One scan, then cleanup; used by the GitHub workflow. Closing folds everything into ah.db. */
    private void once() throws Exception {
        try {
            // tells the workflow whether there is anything new to upload
            if (scanAll()) java.nio.file.Files.writeString(Path.of("snapshot.changed"), "1");
            int removed = db.prune(cfg.retentionDays);
            if (removed > 0) log("Pruned " + removed + " rows older than " + cfg.retentionDays + " days");
        } finally {
            db.close();
        }
    }

    /** Local side of the cloud setup: refresh from GitHub, then layer the addon's data on top. */
    private void syncLoop() {
        CloudSync sync = new CloudSync(cfg, db);
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor();
        ex.scheduleWithFixedDelay(() -> {
            try {
                if (sync.pull()) {
                    importer.forceNext();
                    importer.importNew();
                    if (!cfg.addonDataPath.isEmpty()) exportAddonData();
                }
            } catch (Throwable t) {
                log("Sync failed: " + t);
            }
        }, 0, cfg.syncMinutes, TimeUnit.MINUTES);
        ex.scheduleWithFixedDelay(() -> {
            try {
                if (importer.importNew() && !cfg.addonDataPath.isEmpty()) exportAddonData();
            } catch (Throwable t) {
                log("Addon import failed: " + t);
            }
        }, 1, 1, TimeUnit.MINUTES);
        log("Sync mode: pulling the cloud database every " + cfg.syncMinutes + " min. Ctrl+C to stop.");
    }

    private void startWeb() throws Exception {
        new WebServer(cfg).start();
        log("Dashboard: http://localhost:" + cfg.webPort);
    }

    private void loop() {
        if (cfg.houseIds.isEmpty()) throw new IllegalStateException("Set house.ids in config.properties (run 'houses' first)");
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor();
        ex.scheduleWithFixedDelay(() -> {
            try {
                scanAll();
            } catch (Throwable t) { // keep the loop alive on any error
                log("Scan failed: " + t);
            }
        }, 0, cfg.pollMinutes, TimeUnit.MINUTES);
        // the game writes FlipScout's file on /reload or logout: pick it up within a minute
        // (same single thread as the scans, so the database is never used concurrently)
        ex.scheduleWithFixedDelay(() -> {
            try {
                if (importer.importNew() && !cfg.addonDataPath.isEmpty()) exportAddonData();
            } catch (Throwable t) {
                log("Addon import failed: " + t);
            }
        }, 1, 1, TimeUnit.MINUTES);
        log("Running. Checking every " + cfg.pollMinutes + " min. Ctrl+C to stop.");
    }

    /** Returns true if anything new was stored. */
    private boolean scanAll() throws Exception {
        if (cfg.houseIds.isEmpty()) throw new IllegalStateException("Set house.ids in config.properties (run 'houses' first)");
        boolean changed = importer.importNew();
        for (int house : cfg.houseIds) changed |= scanHouse(house);
        if (changed && !cfg.addonDataPath.isEmpty()) exportAddonData();
        return changed;
    }

    /** Returns true if a new snapshot was processed. */
    private boolean scanHouse(int houseId) throws Exception {
        BlizzardClient.Snapshot snap = api.fetchHouse(houseId);
        if (snap.lastModified().equals(db.lastModified(houseId))) {
            log("House " + houseId + ": no new snapshot yet");
            return false;
        }
        long now = System.currentTimeMillis() / 1000;
        List<Listing> listings = snap.listings();
        List<ItemStats> stats = Collector.stats(listings);
        long gap = now - db.lastSnapshotTs(houseId);
        List<Sale> sales = gap <= MAX_GAP_SEC
                ? Collector.sales(db.liveListings(houseId), listings)
                : List.of(); // scanner was off: can't tell sold from expired
        if (sales.isEmpty() && gap > MAX_GAP_SEC && db.lastSnapshotTs(houseId) > 0)
            log("House " + houseId + ": gap of " + gap / 60 + " min since last snapshot, sales not estimated this time");
        db.saveSnapshot(houseId, now, snap.lastModified(), listings, stats, sales);
        log(String.format("House %d: %d listings, %d items, %d estimated sales", houseId, listings.size(), stats.size(), sales.size()));

        Map<Integer, ItemValue> values = values(houseId);
        List<Deal> fresh = new ArrayList<>();
        for (Deal d : DealFinder.find(listings, values, cfg)) {
            if (!db.alreadyAlerted(houseId, d.listing().auctionId())) {
                fresh.add(d);
                db.markAlerted(houseId, d.listing().auctionId(), now);
            }
        }
        notifier.send(houseId, fresh);
        return true;
    }

    private Map<Integer, ItemValue> values(int houseId) throws Exception {
        long since = System.currentTimeMillis() / 1000 - cfg.historyDays * 86400L;
        double days = Math.min(cfg.historyDays, db.historyDays(houseId));
        return db.itemValues(houseId, since, days);
    }

    private void exportAddonData() throws Exception {
        Map<Integer, Map<Integer, ItemValue>> all = new HashMap<>();
        for (int house : cfg.houseIds) all.put(house, values(house));
        LuaExporter.write(Path.of(cfg.addonDataPath), all, cfg);
        log("Addon data written to " + cfg.addonDataPath);
    }

    static void log(String msg) {
        System.out.println("[" + LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "] " + msg);
    }
}
