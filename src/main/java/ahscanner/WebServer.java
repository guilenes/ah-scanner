package ahscanner;

import ahscanner.Database.ItemValue;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Local dashboard on http://localhost:{web.port}. Read-only, with its own database connection
 * (SQLite WAL lets it read while the scanner writes). Only listens on localhost.
 *
 *   GET /                  the page (src/main/resources/web/index.html)
 *   GET /api/items?house=  every item: normal price, lowest now, quantity, sales/day, history depth
 *   GET /api/item?house=&id=  one item: price history, sales per day, current listings
 *   GET /api/deals?house=  current deals (same rules as the alerts)
 *   GET /api/bis           best-in-slot lists of every spec (from the AtlasLoot BiS addon)
 *   GET /icon?id=          the item's icon (Blizzard item media, cached in icons.properties)
 */
public final class WebServer {
    private final Config cfg;
    private final Connection c;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<Integer, CachedItems> cache = new HashMap<>();
    private final BlizzardClient blizzard;
    /** itemId -> icon URL, or "" when Blizzard has none. Kept outside ah.db, which sync replaces. */
    private final java.util.concurrent.ConcurrentHashMap<Integer, String> icons = new java.util.concurrent.ConcurrentHashMap<>();
    private final Path iconFile;
    private final BisData bis;
    /** At most this many icon downloads from Blizzard at once. */
    private final java.util.concurrent.Semaphore iconSlots = new java.util.concurrent.Semaphore(6);

    private record CachedItems(long version, List<Map<String, Object>> rows, Map<Integer, ItemValue> values) {}

    public WebServer(Config cfg) throws SQLException {
        this.cfg = cfg;
        this.c = DriverManager.getConnection("jdbc:sqlite:" + cfg.dbPath);
        this.blizzard = new BlizzardClient(cfg);
        this.bis = new BisData(cfg.bisPath.isEmpty() ? null : Path.of(cfg.bisPath));
        this.iconFile = Path.of(cfg.dbPath).toAbsolutePath().resolveSibling("icons.properties");
        if (Files.exists(iconFile)) {
            java.util.Properties p = new java.util.Properties();
            try (var r = Files.newBufferedReader(iconFile)) { p.load(r); } catch (IOException ignored) { }
            p.forEach((k, v) -> icons.put(Integer.parseInt((String) k), (String) v));
        }
    }

    public void start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", cfg.webPort), 0);
        server.createContext("/", this::handle);
        // plenty of threads so icon downloads never hold up the page; database access is synchronized
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(32));
        server.start();
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            int house = q.containsKey("house") ? Integer.parseInt(q.get("house")) : cfg.houseIds.get(0);
            switch (path) {
                case "/" -> resource(ex, "/web/index.html", "text/html; charset=utf-8");
                case "/chart.js" -> resource(ex, "/web/chart.umd.js", "text/javascript; charset=utf-8");
                case "/hammer.js" -> resource(ex, "/web/hammer.min.js", "text/javascript; charset=utf-8");
                case "/chart-zoom.js" -> resource(ex, "/web/chartjs-plugin-zoom.min.js", "text/javascript; charset=utf-8");
                case "/api/houses" -> send(ex, 200, json.writeValueAsString(cfg.houseIds));
                case "/icon" -> icon(ex, Integer.parseInt(q.get("id")));
                case "/api/bis" -> send(ex, 200, json.writeValueAsString(bis.get()));
                case "/api/items" -> { String b; synchronized (this) { b = json.writeValueAsString(items(house).rows()); } send(ex, 200, b); }
                case "/api/item" -> { String b; synchronized (this) { b = json.writeValueAsString(item(house, Integer.parseInt(q.get("id")))); } send(ex, 200, b); }
                case "/api/deals" -> { String b; synchronized (this) { b = json.writeValueAsString(deals(house)); } send(ex, 200, b); }
                default -> send(ex, 404, "{\"error\":\"not found\"}");
            }
        } catch (Exception e) {
            send(ex, 500, json.writeValueAsString(Map.of("error", String.valueOf(e))));
        }
    }

    // ---------- data ----------

    private long version(int house) throws SQLException {
        // changes when a snapshot, item names or item details are added
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COALESCE(MAX(id),0) * 1000000 + (SELECT COUNT(*) FROM item_names) * 7 + (SELECT COUNT(*) FROM item_info) FROM snapshots WHERE house_id=?")) {
            ps.setInt(1, house);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** Item table, recomputed only when a new snapshot arrives. */
    private CachedItems items(int house) throws SQLException {
        long v = version(house);
        CachedItems cached = cache.get(house);
        if (cached != null && cached.version() == v) return cached;

        long now = System.currentTimeMillis() / 1000;
        long since = now - cfg.historyDays * 86400L;
        double days;
        try (PreparedStatement ps = c.prepareStatement("SELECT MIN(ts) FROM snapshots WHERE house_id=?")) {
            ps.setInt(1, house);
            ResultSet rs = ps.executeQuery();
            long first = rs.next() ? rs.getLong(1) : now;
            days = Math.max(1.0 / 24, Math.min(cfg.historyDays, (now - first) / 86400.0));
        }
        Map<Integer, List<Long>> prices = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT item_id, market_unit FROM item_prices WHERE house_id=? AND ts>=?")) {
            ps.setInt(1, house); ps.setLong(2, since);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) prices.computeIfAbsent(rs.getInt(1), k -> new ArrayList<>()).add(rs.getLong(2));
        }
        Map<Integer, Long> sold = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT item_id, SUM(quantity) FROM sales WHERE house_id=? AND ts>=? GROUP BY item_id")) {
            ps.setInt(1, house); ps.setLong(2, since);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) sold.put(rs.getInt(1), rs.getLong(2));
        }
        // latest state: newest snapshot that contains the item
        Map<Integer, long[]> latest = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT p.item_id, p.min_unit, p.quantity, p.listings, p.ts FROM item_prices p
                JOIN (SELECT item_id, MAX(ts) mts FROM item_prices WHERE house_id=? GROUP BY item_id) m
                  ON p.item_id=m.item_id AND p.ts=m.mts WHERE p.house_id=?""")) {
            ps.setInt(1, house); ps.setInt(2, house);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) latest.put(rs.getInt(1), new long[]{rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)});
        }
        Map<Integer, String> names = names();
        Map<Integer, Map<String, Object>> info = info();

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<Integer, ItemValue> values = new HashMap<>();
        for (var e : prices.entrySet()) {
            int id = e.getKey();
            List<Long> p = e.getValue();
            p.sort(null);
            long median = p.get(p.size() / 2);
            double perDay = sold.getOrDefault(id, 0L) / days;
            values.put(id, new ItemValue(id, median, perDay, p.size()));
            long[] l = latest.getOrDefault(id, new long[]{0, 0, 0, 0});
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", id);
            r.put("name", names.get(id));
            r.put("market", median);
            r.put("min", l[0]);
            r.put("qty", l[1]);
            r.put("listings", l[2]);
            r.put("seen", l[3]);
            r.put("salesPerDay", Math.round(perDay * 10) / 10.0);
            r.put("snapshots", p.size());
            r.put("trusted", p.size() >= cfg.historyMinSnapshots);
            r.putAll(info.getOrDefault(id, Map.of()));
            rows.add(r);
        }
        CachedItems fresh = new CachedItems(v, rows, values);
        cache.put(house, fresh);
        return fresh;
    }

    private Map<String, Object> item(int house, int id) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", names().get(id));
        out.putAll(info().getOrDefault(id, Map.of()));
        List<long[]> history = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT p.ts, p.min_unit, p.market_unit, p.quantity, s.last_modified LIKE 'addon%', p.listings
                FROM item_prices p JOIN snapshots s ON s.id=p.snapshot_id
                WHERE p.house_id=? AND p.item_id=? ORDER BY p.ts""")) {
            ps.setInt(1, house); ps.setInt(2, id);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) history.add(new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6)});
        }
        out.put("history", history); // [ts, min, market, quantity, fromAddon, listings]
        List<long[]> salesBySnap = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT ts, SUM(quantity) FROM sales WHERE house_id=? AND item_id=? GROUP BY ts ORDER BY ts")) {
            ps.setInt(1, house); ps.setInt(2, id);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) salesBySnap.add(new long[]{rs.getLong(1), rs.getLong(2)});
        }
        out.put("salesBySnapshot", salesBySnap); // [ts, units sold since the previous snapshot]
        List<long[]> sales = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT ts/86400, SUM(quantity) FROM sales WHERE house_id=? AND item_id=? GROUP BY ts/86400 ORDER BY 1")) {
            ps.setInt(1, house); ps.setInt(2, id);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) sales.add(new long[]{rs.getLong(1) * 86400, rs.getLong(2)});
        }
        out.put("salesByDay", sales);
        List<Map<String, Object>> listings = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT unit_price, quantity, time_left FROM live_listings WHERE house_id=? AND item_id=? ORDER BY unit_price LIMIT 50")) {
            ps.setInt(1, house); ps.setInt(2, id);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) listings.add(Map.of("unit", rs.getLong(1), "qty", rs.getInt(2), "timeLeft", String.valueOf(rs.getString(3))));
        }
        out.put("listings", listings);
        ItemValue v = items(house).values().get(id);
        if (v != null) {
            out.put("market", v.marketValue());
            out.put("salesPerDay", Math.round(v.salesPerDay() * 10) / 10.0);
            out.put("snapshots", v.snapshots());
        }
        out.put("dealRatio", cfg.dealRatio);
        return out;
    }

    private List<Map<String, Object>> deals(int house) throws SQLException {
        Map<Integer, ItemValue> values = items(house).values();
        List<Listing> live = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT auction_id, item_id, quantity, unit_price, time_left FROM live_listings WHERE house_id=?")) {
            ps.setInt(1, house);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) live.add(new Listing(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getString(5)));
        }
        Map<Integer, String> names = names();
        Map<Integer, Map<String, Object>> info = info();
        List<Map<String, Object>> out = new ArrayList<>();
        for (DealFinder.Deal d : DealFinder.find(live, values, cfg)) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", d.listing().itemId());
            r.put("name", names.get(d.listing().itemId()));
            r.put("unit", d.listing().unitPrice());
            r.put("qty", d.listing().quantity());
            r.put("market", d.value().marketValue());
            r.put("ratio", Math.round(d.ratio() * 100));
            r.put("profit", d.profit());
            r.put("salesPerDay", Math.round(d.value().salesPerDay() * 10) / 10.0);
            r.putAll(info.getOrDefault(d.listing().itemId(), Map.of()));
            out.add(r);
        }
        return out;
    }

    /** Item details from the addon, with short JSON keys. */
    private Map<Integer, Map<String, Object>> info() throws SQLException {
        Map<Integer, Map<String, Object>> m = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT item_id, quality, item_level, required_level, type, subtype, equip_slot,
                       stack_size, vendor_price, bind_type, reagent FROM item_info""")) {
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("quality", rs.getInt(2));
                r.put("ilvl", rs.getInt(3));
                r.put("reqLevel", rs.getInt(4));
                r.put("type", rs.getString(5));
                r.put("subtype", rs.getString(6));
                r.put("slot", rs.getString(7));
                r.put("stack", rs.getInt(8));
                r.put("vendor", rs.getLong(9));
                r.put("bind", rs.getInt(10));
                r.put("reagent", rs.getInt(11) == 1);
                m.put(rs.getInt(1), r);
            }
        } catch (SQLException e) {
            if (!String.valueOf(e.getMessage()).contains("no such table")) throw e;
        }
        return m;
    }

    /** Redirects to the item's icon; fetched from Blizzard once, then served from the cache. */
    private void icon(HttpExchange ex, int id) throws IOException {
        String url = icons.get(id);
        if (url == null) {
            try {
                if (!iconSlots.tryAcquire(15, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("busy");
                try {
                    String found = blizzard.itemIconUrl(id);
                    url = found == null ? "" : found;
                } finally {
                    iconSlots.release();
                }
            } catch (Exception e) {
                url = null; // network error or busy: placeholder now, try again next time
            }
            if (url != null) {
                icons.put(id, url);
                saveIcons();
            }
        }
        if (url != null && !url.isEmpty()) {
            ex.getResponseHeaders().set("Location", url);
            ex.getResponseHeaders().set("Cache-Control", "max-age=604800");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        } else {
            byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg' width='36' height='36'><rect width='36' height='36' rx='4' fill='#2a2e36'/><text x='18' y='24' font-size='16' text-anchor='middle' fill='#8a919c' font-family='sans-serif'>?</text></svg>".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "image/svg+xml");
            ex.sendResponseHeaders(200, svg.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(svg); }
        }
    }

    private synchronized void saveIcons() {
        java.util.Properties p = new java.util.Properties();
        icons.forEach((k, v) -> p.setProperty(String.valueOf(k), v));
        try (var w = Files.newBufferedWriter(iconFile)) { p.store(w, "item icon URLs (empty = none on Blizzard)"); } catch (IOException ignored) { }
    }

    private Map<Integer, String> names() throws SQLException {
        Map<Integer, String> m = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT item_id, name FROM item_names")) {
            ResultSet rs = ps.executeQuery();
            while (rs.next()) m.put(rs.getInt(1), rs.getString(2));
        }
        return m;
    }

    // ---------- http ----------

    /** Serves a file bundled in src/main/resources (the page and Chart.js, so it works offline). */
    private void resource(HttpExchange ex, String path, String type) throws IOException {
        try (InputStream in = WebServer.class.getResourceAsStream(path)) {
            if (in == null) { send(ex, 500, "{\"error\":\"" + path + " missing from resources\"}"); return; }
            byte[] body = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", type);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
        }
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8),
                    URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }
}
