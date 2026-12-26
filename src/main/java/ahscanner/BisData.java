package ahscanner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-in-slot lists read from the AtlasLoot Forever BiS addon (AtlasLootClassic_BiS/bisDB.lua).
 * Each spec has slots (Head, Neck...) with items ranked 1 (best) to 6. The file is re-read when it
 * changes, so an addon update (new phase) is picked up automatically.
 */
public final class BisData {
    private static final Pattern SPEC = Pattern.compile("data\\[\"([^\"]+)\"\\]\\s*=\\s*\\{\\s*name\\s*=\\s*AL\\[\"([^\"]+)\"\\]");
    private static final Pattern SLOT = Pattern.compile("name\\s*=\\s*format\\(AL\\[\"([^\"]+)\"\\]");
    private static final Pattern ITEM = Pattern.compile("\\{\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\}");

    private final Path file;
    private long mtime = -1;
    private Map<String, Object> json = Map.of("specs", List.of(), "items", Map.of());

    public BisData(Path file) {
        this.file = file;
    }

    /** {specs: [{key, name, class, phase}], items: {itemId: [[specKey, slot, rank], ...]}} */
    public synchronized Map<String, Object> get() {
        try {
            if (file == null || !Files.exists(file)) return json;
            long m = Files.getLastModifiedTime(file).toMillis();
            if (m != mtime) {
                json = parse(Files.readString(file, StandardCharsets.UTF_8));
                mtime = m;
            }
        } catch (Exception e) {
            Main.log("BiS file could not be read: " + e);
        }
        return json;
    }

    static Map<String, Object> parse(String text) {
        List<Map<String, String>> specs = new ArrayList<>();
        Map<Integer, List<Object[]>> items = new HashMap<>();
        Matcher sm = SPEC.matcher(text);
        List<int[]> bounds = new ArrayList<>();
        List<String[]> heads = new ArrayList<>();
        while (sm.find()) { bounds.add(new int[]{sm.end()}); heads.add(new String[]{sm.group(1), sm.group(2)}); }
        for (int i = 0; i < heads.size(); i++) {
            String key = heads.get(i)[0], title = heads.get(i)[1];
            String body = text.substring(bounds.get(i)[0], i + 1 < bounds.size() ? text.lastIndexOf("data[", bounds.get(i + 1)[0]) : text.length());
            // "Rogue Combat BiS (Phase 0)" -> name "Rogue Combat", class "Rogue", phase "Phase 0"
            Matcher pm = Pattern.compile("^(.*?)\\s+BiS\\s*\\(([^)]*)\\)").matcher(title);
            String name = title, phase = "";
            if (pm.find()) { name = pm.group(1); phase = pm.group(2); }
            Map<String, String> spec = new LinkedHashMap<>();
            spec.put("key", key); spec.put("name", name); spec.put("class", name.split(" ")[0]); spec.put("phase", phase);
            specs.add(spec);
            // each slot block runs from its "name = format(AL[...])" to the next one
            Matcher slm = SLOT.matcher(body);
            List<Integer> starts = new ArrayList<>(); List<String> slots = new ArrayList<>();
            while (slm.find()) { starts.add(slm.end()); slots.add(slm.group(1)); }
            for (int s = 0; s < slots.size(); s++) {
                String block = body.substring(starts.get(s), s + 1 < starts.size() ? starts.get(s + 1) : body.length());
                Matcher im = ITEM.matcher(block);
                while (im.find()) {
                    items.computeIfAbsent(Integer.parseInt(im.group(2)), k -> new ArrayList<>())
                         .add(new Object[]{key, slots.get(s), Integer.parseInt(im.group(1))});
                }
            }
        }
        return Map.of("specs", specs, "items", items);
    }
}
