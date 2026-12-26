package ahscanner;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Reads config.properties. */
public final class Config {
    public final String clientId, clientSecret, region, dbPath, discordWebhook, addonDataPath, addonSavedVariablesPath,
            githubRepo, githubToken, bisPath;
    public final int rulesetId, pollMinutes, historyDays, historyMinSnapshots, webPort, retentionDays, syncMinutes;
    public final List<Integer> houseIds;
    public final double dealRatio, dealMinProfitGold, dealMinSalesPerDay, ahCut;

    private Config(Properties p) {
        clientId = req(p, "client.id");
        clientSecret = req(p, "client.secret");
        region = p.getProperty("region", "eu").trim();
        rulesetId = Integer.parseInt(p.getProperty("ruleset.id", "2").trim());
        houseIds = parseIds(p.getProperty("house.ids", ""));
        pollMinutes = Integer.parseInt(p.getProperty("poll.minutes", "15").trim());
        dbPath = p.getProperty("db.path", "ah.db").trim();
        dealRatio = Double.parseDouble(p.getProperty("deal.ratio", "0.6").trim());
        dealMinProfitGold = Double.parseDouble(p.getProperty("deal.min.profit.gold", "20").trim());
        dealMinSalesPerDay = Double.parseDouble(p.getProperty("deal.min.sales.per.day", "2").trim());
        historyDays = Integer.parseInt(p.getProperty("history.days", "7").trim());
        historyMinSnapshots = Integer.parseInt(p.getProperty("history.min.snapshots", "24").trim());
        ahCut = Double.parseDouble(p.getProperty("ah.cut", "0.05").trim());
        discordWebhook = p.getProperty("discord.webhook", "").trim();
        addonDataPath = p.getProperty("addon.data.path", "").trim();
        addonSavedVariablesPath = p.getProperty("addon.savedvariables.path", "").trim();
        webPort = Integer.parseInt(p.getProperty("web.port", "8080").trim());
        retentionDays = Integer.parseInt(p.getProperty("history.retention.days", "30").trim());
        githubRepo = p.getProperty("github.repo", "").trim();
        githubToken = p.getProperty("github.token", "").trim();
        syncMinutes = Integer.parseInt(p.getProperty("sync.minutes", "15").trim());
        // BiS lists: AtlasLoot Forever BiS addon file; by default next to FlipScout in the AddOns folder
        String bis = p.getProperty("bis.path", "").trim();
        if (bis.isEmpty() && !addonDataPath.isEmpty()) {
            java.nio.file.Path addons = java.nio.file.Path.of(addonDataPath).getParent();
            if (addons != null && addons.getParent() != null)
                bis = addons.getParent().resolve("AtlasLootClassic_BiS").resolve("bisDB.lua").toString();
        }
        bisPath = bis;
    }

    public static Config load(Path path) throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(path)) {
            p.load(r);
        }
        return new Config(p);
    }

    private static String req(Properties p, String key) {
        String v = p.getProperty(key, "").trim();
        if (v.isEmpty()) throw new IllegalArgumentException("Missing " + key + " in config.properties");
        return v;
    }

    private static List<Integer> parseIds(String s) {
        List<Integer> ids = new ArrayList<>();
        for (String part : s.split(",")) {
            if (!part.isBlank()) ids.add(Integer.parseInt(part.trim()));
        }
        return ids;
    }
}
