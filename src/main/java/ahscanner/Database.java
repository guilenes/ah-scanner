package ahscanner;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** SQLite storage: price history, current listings, estimated sales, sent alerts. */
public final class Database implements AutoCloseable {
    private final Connection c;

    public Database(String path) throws SQLException {
        c = DriverManager.getConnection("jdbc:sqlite:" + path);
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
        }
        createSchema();
    }

    /** Creates missing tables; also run after a restore, which may bring an older schema. */
    private void createSchema() throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("""
                CREATE TABLE IF NOT EXISTS item_info(
                  item_id INTEGER PRIMARY KEY, quality INTEGER, item_level INTEGER, required_level INTEGER,
                  class_id INTEGER, subclass_id INTEGER, type TEXT, subtype TEXT, equip_slot TEXT,
                  stack_size INTEGER, vendor_price INTEGER, bind_type INTEGER, reagent INTEGER, icon INTEGER)""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS snapshots(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  house_id INTEGER NOT NULL, ts INTEGER NOT NULL, last_modified TEXT)""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS item_prices(
                  snapshot_id INTEGER NOT NULL, house_id INTEGER NOT NULL, item_id INTEGER NOT NULL,
                  ts INTEGER NOT NULL, min_unit INTEGER NOT NULL, market_unit INTEGER NOT NULL,
                  quantity INTEGER NOT NULL, listings INTEGER NOT NULL)""");
            s.execute("CREATE INDEX IF NOT EXISTS ip_item ON item_prices(house_id, item_id, ts)");
            s.execute("CREATE INDEX IF NOT EXISTS ip_ts ON item_prices(ts)");
            s.execute("""
                CREATE TABLE IF NOT EXISTS live_listings(
                  house_id INTEGER NOT NULL, auction_id INTEGER NOT NULL, item_id INTEGER NOT NULL,
                  unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL, time_left TEXT,
                  PRIMARY KEY(house_id, auction_id))""");
            s.execute("""
                CREATE TABLE IF NOT EXISTS sales(
                  house_id INTEGER NOT NULL, item_id INTEGER NOT NULL, ts INTEGER NOT NULL,
                  quantity INTEGER NOT NULL, unit_price INTEGER NOT NULL)""");
            s.execute("CREATE INDEX IF NOT EXISTS sales_item ON sales(house_id, item_id, ts)");
            s.execute("CREATE TABLE IF NOT EXISTS item_names(item_id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
            s.execute("""
                CREATE TABLE IF NOT EXISTS alerts(
                  house_id INTEGER NOT NULL, auction_id INTEGER NOT NULL, ts INTEGER NOT NULL,
                  PRIMARY KEY(house_id, auction_id))""");
        }
    }

    public String lastModified(int houseId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT last_modified FROM snapshots WHERE house_id=? AND last_modified NOT LIKE 'addon%' ORDER BY id DESC LIMIT 1")) {
            ps.setInt(1, houseId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : null;
        }
    }

    public Map<Long, Listing> liveListings(int houseId) throws SQLException {
        Map<Long, Listing> m = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT auction_id,item_id,quantity,unit_price,time_left FROM live_listings WHERE house_id=?")) {
            ps.setInt(1, houseId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                m.put(rs.getLong(1), new Listing(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getString(5)));
            }
        }
        return m;
    }

    /** Writes one whole snapshot in a single transaction. */
    public void saveSnapshot(int houseId, long ts, String lastModified, List<Listing> listings,
                             List<ItemStats> stats, List<Sale> sales) throws SQLException {
        c.setAutoCommit(false);
        try {
            long snapId;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO snapshots(house_id,ts,last_modified) VALUES(?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setInt(1, houseId); ps.setLong(2, ts); ps.setString(3, lastModified);
                ps.executeUpdate();
                ResultSet k = ps.getGeneratedKeys(); k.next(); snapId = k.getLong(1);
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO item_prices VALUES(?,?,?,?,?,?,?,?)")) {
                for (ItemStats s : stats) {
                    ps.setLong(1, snapId); ps.setInt(2, houseId); ps.setInt(3, s.itemId()); ps.setLong(4, ts);
                    ps.setLong(5, s.minUnit()); ps.setLong(6, s.marketUnit()); ps.setLong(7, s.quantity()); ps.setInt(8, s.listings());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO sales VALUES(?,?,?,?,?)")) {
                for (Sale s : sales) {
                    ps.setInt(1, houseId); ps.setInt(2, s.itemId()); ps.setLong(3, ts); ps.setInt(4, s.quantity()); ps.setLong(5, s.unitPrice());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement del = c.prepareStatement("DELETE FROM live_listings WHERE house_id=?")) {
                del.setInt(1, houseId); del.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO live_listings VALUES(?,?,?,?,?,?)")) {
                for (Listing l : listings) {
                    ps.setInt(1, houseId); ps.setLong(2, l.auctionId()); ps.setInt(3, l.itemId());
                    ps.setLong(4, l.unitPrice()); ps.setInt(5, l.quantity()); ps.setString(6, l.timeLeft());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Market value, liquidity and history depth of every item in a house. */
    public Map<Integer, ItemValue> itemValues(int houseId, long sinceTs, double days) throws SQLException {
        Map<Integer, List<Long>> prices = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT item_id, market_unit FROM item_prices WHERE house_id=? AND ts>=?")) {
            ps.setInt(1, houseId); ps.setLong(2, sinceTs);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) prices.computeIfAbsent(rs.getInt(1), k -> new ArrayList<>()).add(rs.getLong(2));
        }
        Map<Integer, Long> sold = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT item_id, SUM(quantity) FROM sales WHERE house_id=? AND ts>=? GROUP BY item_id")) {
            ps.setInt(1, houseId); ps.setLong(2, sinceTs);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) sold.put(rs.getInt(1), rs.getLong(2));
        }
        Map<Integer, ItemValue> out = new HashMap<>();
        for (var e : prices.entrySet()) {
            List<Long> p = e.getValue();
            p.sort(null);
            long median = p.get(p.size() / 2);
            double perDay = sold.getOrDefault(e.getKey(), 0L) / Math.max(days, 1.0 / 24);
            out.put(e.getKey(), new ItemValue(e.getKey(), median, perDay, p.size()));
        }
        return out;
    }

    /** Age of the oldest snapshot of a house, in days. */
    public double historyDays(int houseId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT MIN(ts) FROM snapshots WHERE house_id=?")) {
            ps.setInt(1, houseId);
            ResultSet rs = ps.executeQuery();
            if (!rs.next() || rs.getLong(1) == 0) return 0;
            return (System.currentTimeMillis() / 1000.0 - rs.getLong(1)) / 86400.0;
        }
    }

    /** Time of the newest snapshot of a house (epoch seconds), 0 if none. */
    public long lastSnapshotTs(int houseId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT MAX(ts) FROM snapshots WHERE house_id=? AND last_modified NOT LIKE 'addon%'")) {
            ps.setInt(1, houseId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /**
     * Deletes sales estimated across a gap longer than maxGapSec (the scanner was off):
     * listings that expired or were cancelled meanwhile would otherwise count as sold.
     * Returns the number of rows removed.
     */
    public int purgeSalesAfterGaps(long maxGapSec) throws SQLException {
        int removed = 0;
        List<long[]> bad = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT house_id, ts FROM snapshots WHERE last_modified NOT LIKE 'addon%' ORDER BY house_id, ts")) {
            long prevHouse = -1, prevTs = 0;
            while (rs.next()) {
                long house = rs.getLong(1), ts = rs.getLong(2);
                if (house == prevHouse && ts - prevTs > maxGapSec) bad.add(new long[]{house, ts});
                prevHouse = house; prevTs = ts;
            }
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM sales WHERE house_id=? AND ts=?")) {
            for (long[] b : bad) {
                ps.setLong(1, b[0]); ps.setLong(2, b[1]);
                removed += ps.executeUpdate();
            }
        }
        return removed;
    }

    /** Newest imported addon scan of a house (epoch seconds), 0 if none. */
    public long lastAddonScanTs(int houseId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT MAX(ts) FROM snapshots WHERE house_id=? AND last_modified LIKE 'addon%'")) {
            ps.setInt(1, houseId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** Stores an addon full-scan summary: prices only (no listings, so no sale estimates). */
    public void saveAddonScan(int houseId, long ts, List<ItemStats> stats) throws SQLException {
        c.setAutoCommit(false);
        try {
            long snapId;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO snapshots(house_id,ts,last_modified) VALUES(?,?,'addon')", Statement.RETURN_GENERATED_KEYS)) {
                ps.setInt(1, houseId); ps.setLong(2, ts);
                ps.executeUpdate();
                ResultSet k = ps.getGeneratedKeys(); k.next(); snapId = k.getLong(1);
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO item_prices VALUES(?,?,?,?,?,?,?,?)")) {
                for (ItemStats s : stats) {
                    ps.setLong(1, snapId); ps.setInt(2, houseId); ps.setInt(3, s.itemId()); ps.setLong(4, ts);
                    ps.setLong(5, s.minUnit()); ps.setLong(6, s.marketUnit()); ps.setLong(7, s.quantity()); ps.setInt(8, s.listings());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Saves item names (from the addon); returns how many were new. */
    public int saveNames(Map<Integer, String> names) throws SQLException {
        int added = 0;
        try (PreparedStatement ps = c.prepareStatement("INSERT OR IGNORE INTO item_names VALUES(?,?)")) {
            for (var e : names.entrySet()) {
                ps.setInt(1, e.getKey()); ps.setString(2, e.getValue());
                added += ps.executeUpdate();
            }
        }
        return added;
    }

    /** Saves item details from the addon ("^"-separated, see FlipScout's saveItemInfo). Returns rows written. */
    public int saveInfo(Map<Integer, String> info) throws SQLException {
        int n = 0;
        try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO item_info VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (var e : info.entrySet()) {
                String[] f = e.getValue().split("\\^", -1);
                if (f.length < 13) continue;
                ps.setInt(1, e.getKey());
                ps.setInt(2, intOr(f[0], -1)); ps.setInt(3, intOr(f[1], 0)); ps.setInt(4, intOr(f[2], 0));
                ps.setInt(5, intOr(f[3], -1)); ps.setInt(6, intOr(f[4], -1));
                ps.setString(7, f[5]); ps.setString(8, f[6]); ps.setString(9, f[7]);
                ps.setInt(10, intOr(f[8], 1)); ps.setLong(11, longOr(f[9], 0)); ps.setInt(12, intOr(f[10], 0));
                ps.setInt(13, intOr(f[11], 0)); ps.setLong(14, longOr(f[12], 0));
                n += ps.executeUpdate();
            }
        }
        return n;
    }

    private static int intOr(String s, int d) { try { return (int) Double.parseDouble(s.trim()); } catch (Exception e) { return d; } }
    private static long longOr(String s, long d) { try { return (long) Double.parseDouble(s.trim()); } catch (Exception e) { return d; } }

    public boolean alreadyAlerted(int houseId, long auctionId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM alerts WHERE house_id=? AND auction_id=?")) {
            ps.setInt(1, houseId); ps.setLong(2, auctionId);
            return ps.executeQuery().next();
        }
    }

    public void markAlerted(int houseId, long auctionId, long ts) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT OR IGNORE INTO alerts VALUES(?,?,?)")) {
            ps.setInt(1, houseId); ps.setLong(2, auctionId); ps.setLong(3, ts);
            ps.executeUpdate();
        }
    }

    /**
     * Deletes history older than retentionDays so the database (and the cloud upload) stays small.
     * Prices are only used over history.days, so 30 days of retention is plenty. Returns rows removed.
     */
    public int prune(int retentionDays) throws SQLException {
        long cutoff = System.currentTimeMillis() / 1000 - retentionDays * 86400L;
        int removed = 0;
        try (Statement s = c.createStatement()) {
            removed += s.executeUpdate("DELETE FROM item_prices WHERE ts < " + cutoff);
            removed += s.executeUpdate("DELETE FROM sales WHERE ts < " + cutoff);
            removed += s.executeUpdate("DELETE FROM alerts WHERE ts < " + cutoff);
            removed += s.executeUpdate("DELETE FROM snapshots WHERE ts < " + cutoff);
            if (removed > 0) s.execute("VACUUM");
        }
        return removed;
    }

    /** Replaces the whole database with the content of another SQLite file (used by sync). */
    public void restoreFrom(java.nio.file.Path file) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.executeUpdate("restore from \"" + file.toAbsolutePath() + "\"");
        }
        createSchema();
    }

    /** Folds the WAL journal into the main file, so ah.db alone holds everything (before uploading it). */
    @Override
    public void close() throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
        c.close();
    }

    /** Per-item summary of one snapshot. marketUnit = average of the cheapest 15% of units. */
    public record ItemStats(int itemId, long minUnit, long marketUnit, long quantity, int listings) {}

    public record Sale(int itemId, int quantity, long unitPrice) {}

    /** marketValue = median of marketUnit over the history window. */
    public record ItemValue(int itemId, long marketValue, double salesPerDay, int snapshots) {}
}
