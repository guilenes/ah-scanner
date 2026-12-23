package ahscanner;

import ahscanner.Database.ItemStats;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Imports the full-scan summaries that FlipScout saves in its SavedVariables file
 * (WTF/Account/<ACCOUNT>/SavedVariables/FlipScout.lua). The game writes that file when you
 * log out or /reload. Each summary is one string: "time|house|itemID,min,market,quantity,listings;..."
 */
public final class AddonImporter {
    /** Lines of the names table as the game writes it:  [13511] = "Flask of Distilled Wisdom", */
    private static final Pattern NAME = Pattern.compile("\\[(\\d+)\\]\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern SCAN = Pattern.compile("\"(\\d+)\\|(\\d+)\\|([0-9,;]*)\"");
    private final Config cfg;
    private final Database db;
    private long lastMtime = -1;

    public AddonImporter(Config cfg, Database db) {
        this.cfg = cfg;
        this.db = db;
    }

    /** After sync replaced the database, the next call re-reads the file even if it didn't change. */
    public void forceNext() {
        lastMtime = -1;
    }

    /** Returns true if new scans were imported. Never throws: a bad file must not stop the API scan. */
    public boolean importNew() {
        if (cfg.addonSavedVariablesPath.isEmpty()) return false;
        try {
            Path file = Path.of(cfg.addonSavedVariablesPath);
            if (!Files.exists(file)) return false;
            long mtime = Files.getLastModifiedTime(file).toMillis();
            if (mtime == lastMtime) return false;
            lastMtime = mtime;

            String text = Files.readString(file, StandardCharsets.UTF_8);
            importNames(text);
            Matcher m = SCAN.matcher(text);
            int imported = 0;
            while (m.find()) {
                long ts = Long.parseLong(m.group(1));
                int house = Integer.parseInt(m.group(2));
                if (!cfg.houseIds.contains(house) || ts <= db.lastAddonScanTs(house)) continue;
                List<ItemStats> stats = parse(m.group(3));
                if (stats.isEmpty()) continue;
                db.saveAddonScan(house, ts, stats);
                imported++;
                log("Imported addon full scan from " + java.time.Instant.ofEpochSecond(ts) + " (" + stats.size() + " items, house " + house + ")");
            }
            return imported > 0;
        } catch (Exception e) {
            log("Addon import failed: " + e);
            return false;
        }
    }

    private void importNames(String text) throws java.sql.SQLException {
        int added = db.saveNames(table(text, "names"));
        if (added > 0) log("Imported " + added + " item names from the addon");
        var info = table(text, "info");
        if (!info.isEmpty()) {
            int n = db.saveInfo(info);
            if (n > 0) log("Imported details (rarity, level, type...) for " + n + " items");
        }
    }

    /** Reads a { [id] = "text", ... } table of FlipScoutLog by key. */
    private static java.util.Map<Integer, String> table(String text, String key) {
        java.util.Map<Integer, String> out = new java.util.HashMap<>();
        int start = text.indexOf("[\"" + key + "\"]");
        if (start < 0) return out;
        int end = text.indexOf("}", start);
        Matcher m = NAME.matcher(text.substring(start, end < 0 ? text.length() : end));
        while (m.find()) out.put(Integer.parseInt(m.group(1)), m.group(2).replace("\\\"", "\"").replace("\\\\", "\\"));
        return out;
    }

    private static List<ItemStats> parse(String body) {
        List<ItemStats> out = new ArrayList<>();
        for (String entry : body.split(";")) {
            String[] f = entry.split(",");
            if (f.length != 5) continue;
            out.add(new ItemStats(Integer.parseInt(f[0]), Long.parseLong(f[1]), Long.parseLong(f[2]),
                    Long.parseLong(f[3]), Integer.parseInt(f[4])));
        }
        return out;
    }

    private static void log(String msg) {
        System.out.println("[" + java.time.LocalTime.now().withNano(0) + "] " + msg);
    }
}
