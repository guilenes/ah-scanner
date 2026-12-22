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
 */
public final class WebServer {
    private final Config cfg;
    private final Connection c;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<Integer, CachedItems> cache = new HashMap<>();

    private record CachedItems(long version, List<Map<String, Object>> rows, Map<Integer, ItemValue> values) {}

    public WebServer(Config cfg) throws SQLException {
        this.cfg = cfg;
        this.c = DriverManager.getConnection("jdbc:sqlite:" + cfg.dbPath);
    }

    public void start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", cfg.webPort), 0);
        server.createContext("/", this::handle);
        server.setExecutor(null); // one thread: the SQLite connection is never shared between threads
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
                case "/api/houses" -> send(ex, 200, json.writeValueAsString(cfg.houseIds));
                case "/api/items" -> send(ex, 200, json.writeValueAsString(items(house).rows()));
                case "/api/item" -> send(ex, 200, json.writeValueAsString(item(house, Integer.parseInt(q.get("id")))));
                case "/api/deals" -> send(ex, 200, json.writeValueAsString(deals(house)));
                default -> send(ex, 404, "{\"error\":\"not found\"}");
            }
        } catch (Exception e) {
            send(ex, 500, json.writeValueAsString(Map.of("error", String.valueOf(e))));
        }
    }

    // ---------- data ----------

    private long version(int house) throws SQLException {
        // changes when a snapshot or item names are added
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COALESCE(MAX(id),0) * 1000000 + (SELECT COUNT(*) FROM item_names) FROM snapshots WHERE house_id=?")) {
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
        List<long[]> history = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT p.ts, p.min_unit, p.market_unit, p.quantity, s.last_modified LIKE 'addon%'
                FROM item_prices p JOIN snapshots s ON s.id=p.snapshot_id
                WHERE p.house_id=? AND p.item_id=? ORDER BY p.ts""")) {
            ps.setInt(1, house); ps.setInt(2, id);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) history.add(new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)});
        }
        out.put("history", history); // [ts, min, market, quantity, fromAddon]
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
            out.add(r);
        }
        return out;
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
