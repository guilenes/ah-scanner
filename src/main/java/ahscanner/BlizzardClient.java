package ahscanner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Battle.net Game Data API client for WoW Forever.
 *
 * Forever has no realms: auction houses belong to rulesets. These endpoints are
 * not officially documented yet (community findings, Nov 2026), so if Blizzard
 * changes them, the paths below are the place to fix.
 *   /data/wow/ruleset/{id}/auctions/                    house index (trailing slash required)
 *   /data/wow/ruleset/{id}/auctions/{house}             gear, recipes... (per listing)
 *   /data/wow/ruleset/{id}/auctions/{house}/commodities mats, consumables (per unit)
 */
public final class BlizzardClient {
    private final Config cfg;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final ObjectMapper json = new ObjectMapper();
    private String token;
    private Instant tokenExpiry = Instant.EPOCH;

    public BlizzardClient(Config cfg) {
        this.cfg = cfg;
    }

    /** Result of fetching one house: listings plus the snapshot's Last-Modified header. */
    public record Snapshot(List<Listing> listings, String lastModified) {}

    public JsonNode houseIndex() throws IOException, InterruptedException {
        HttpResponse<String> r = get("/data/wow/ruleset/" + cfg.rulesetId + "/auctions/");
        return json.readTree(r.body());
    }

    /** Fetches listings and commodities of one house and merges them. */
    public Snapshot fetchHouse(int houseId) throws IOException, InterruptedException {
        String base = "/data/wow/ruleset/" + cfg.rulesetId + "/auctions/" + houseId;
        List<Listing> all = new ArrayList<>();

        HttpResponse<String> items = get(base);
        all.addAll(parse(json.readTree(items.body())));
        String modified = items.headers().firstValue("last-modified").orElse("");

        HttpResponse<String> commodities = getOptional(base + "/commodities");
        if (commodities != null) {
            all.addAll(parse(json.readTree(commodities.body())));
            modified += "|" + commodities.headers().firstValue("last-modified").orElse("");
        }
        return new Snapshot(all, modified);
    }

    /**
     * Normalises auctions. Handles both price styles:
     * unit_price (commodities) and buyout for the whole stack (gear, classic style).
     * Listings with bid only and no buyout are skipped: they can't be bought instantly.
     */
    private List<Listing> parse(JsonNode root) {
        List<Listing> out = new ArrayList<>();
        for (JsonNode a : root.path("auctions")) {
            int itemId = a.path("item").path("id").asInt(0);
            int qty = Math.max(1, a.path("quantity").asInt(1));
            long unit;
            if (a.hasNonNull("unit_price")) {
                unit = a.get("unit_price").asLong();
            } else if (a.hasNonNull("buyout") && a.get("buyout").asLong() > 0) {
                unit = a.get("buyout").asLong() / qty;
            } else {
                continue;
            }
            if (itemId == 0 || unit <= 0) continue;
            out.add(new Listing(a.path("id").asLong(), itemId, qty, unit, a.path("time_left").asText("")));
        }
        return out;
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpResponse<String> r = send(path);
        if (r.statusCode() != 200) {
            throw new IOException("GET " + path + " -> HTTP " + r.statusCode() + ": " + abbreviate(r.body()));
        }
        return r;
    }

    /** Like get, but returns null on 404 (e.g. no commodities endpoint). */
    private HttpResponse<String> getOptional(String path) throws IOException, InterruptedException {
        HttpResponse<String> r = send(path);
        if (r.statusCode() == 404) return null;
        if (r.statusCode() != 200) {
            throw new IOException("GET " + path + " -> HTTP " + r.statusCode() + ": " + abbreviate(r.body()));
        }
        return r;
    }

    /**
     * Icon image URL of an item, from the item media API (static namespace).
     * Returns null when Blizzard has no data for the item (many Forever items 404 there).
     */
    public String itemIconUrl(int itemId) throws IOException, InterruptedException {
        HttpResponse<String> r = send("/data/wow/media/item/" + itemId, "static");
        if (r.statusCode() == 404) return null;
        if (r.statusCode() != 200) throw new IOException("item media " + itemId + " -> HTTP " + r.statusCode());
        for (JsonNode a : json.readTree(r.body()).path("assets")) {
            if ("icon".equals(a.path("key").asText())) return a.path("value").asText();
        }
        return null;
    }

    private HttpResponse<String> send(String path) throws IOException, InterruptedException {
        return send(path, "dynamic");
    }

    private HttpResponse<String> send(String path, String kind) throws IOException, InterruptedException {
        String url = "https://" + cfg.region + ".api.blizzard.com" + path
                + "?namespace=" + kind + "-forever-" + cfg.region + "&locale=en_US";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(120))
                .header("Authorization", "Bearer " + token())
                .GET().build();
        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 401) { // token expired early: retry once
            tokenExpiry = Instant.EPOCH;
            req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120))
                    .header("Authorization", "Bearer " + token()).GET().build();
            r = http.send(req, HttpResponse.BodyHandlers.ofString());
        }
        return r;
    }

    private synchronized String token() throws IOException, InterruptedException {
        if (token != null && Instant.now().isBefore(tokenExpiry)) return token;
        String basic = Base64.getEncoder().encodeToString(
                (cfg.clientId + ":" + cfg.clientSecret).getBytes(StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://oauth.battle.net/token"))
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials"))
                .build();
        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException("OAuth failed: HTTP " + r.statusCode() + " " + abbreviate(r.body()));
        JsonNode n = json.readTree(r.body());
        token = n.path("access_token").asText();
        tokenExpiry = Instant.now().plusSeconds(Math.max(60, n.path("expires_in").asLong(3600) - 300));
        return token;
    }

    private static String abbreviate(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
