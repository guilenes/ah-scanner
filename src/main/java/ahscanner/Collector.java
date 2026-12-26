package ahscanner;

import ahscanner.Database.ItemStats;
import ahscanner.Database.Sale;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Turns a raw snapshot into per-item stats and estimated sales. Pure logic, no I/O. */
public final class Collector {

    private Collector() {}

    /** Per item: lowest unit price, average of the cheapest 15% of units, total quantity. */
    public static List<ItemStats> stats(List<Listing> listings) {
        Map<Integer, List<Listing>> byItem = groupByItem(listings);
        List<ItemStats> out = new ArrayList<>();
        for (var e : byItem.entrySet()) {
            List<Listing> ls = e.getValue();
            ls.sort(Comparator.comparingLong(Listing::unitPrice));
            long totalQty = ls.stream().mapToLong(Listing::quantity).sum();
            long target = Math.max(1, Math.round(totalQty * 0.15));
            long taken = 0, cost = 0;
            for (Listing l : ls) {
                long take = Math.min(l.quantity(), target - taken);
                cost += take * l.unitPrice();
                taken += take;
                if (taken >= target) break;
            }
            out.add(new ItemStats(e.getKey(), ls.get(0).unitPrice(), cost / taken, totalQty, ls.size()));
        }
        return out;
    }

    /** Up to this gap every vanished listing is judged; beyond it only ones that couldn't have expired. */
    public static final long SHORT_GAP_SEC = 150 * 60;
    /** VERY_LONG listings have more than 12 h left, so they can't expire within a gap shorter than this. */
    public static final long VERY_LONG_SEC = 12 * 3600;

    /**
     * Estimates sales by comparing with the previous snapshot. The API only shows
     * listings, so this is a guess:
     *  - same listing, lower quantity: the difference was bought (partial buy), whatever the gap;
     *  - listing gone: counted as sold unless it could have expired or a cheaper listing of
     *    the same item is still up (a buyer would have taken the cheaper one, so it was
     *    probably cancelled). "Could have expired" depends on the gap since the previous snapshot:
     *      up to 2.5 h   only SHORT listings (under 30 min left) are skipped;
     *      up to 12 h    only VERY_LONG listings count (more than 12 h left, so they can't have expired);
     *      over 12 h     no vanished listing counts, only partial buys.
     *    Long gaps therefore give underestimates, never inflated numbers.
     */
    public static List<Sale> sales(Map<Long, Listing> previous, List<Listing> current, long gapSec) {
        List<Sale> out = new ArrayList<>();
        if (previous.isEmpty()) return out;
        Map<Long, Listing> now = new HashMap<>();
        Map<Integer, Long> cheapestNow = new HashMap<>();
        for (Listing l : current) {
            now.put(l.auctionId(), l);
            cheapestNow.merge(l.itemId(), l.unitPrice(), Math::min);
        }
        for (Listing old : previous.values()) {
            Listing cur = now.get(old.auctionId());
            if (cur != null) {
                if (cur.quantity() < old.quantity()) {
                    out.add(new Sale(old.itemId(), old.quantity() - cur.quantity(), old.unitPrice()));
                }
                continue;
            }
            if (gapSec > VERY_LONG_SEC) continue;
            if (gapSec > SHORT_GAP_SEC ? !"VERY_LONG".equalsIgnoreCase(old.timeLeft())
                                       : "SHORT".equalsIgnoreCase(old.timeLeft())) continue;
            Long cheapest = cheapestNow.get(old.itemId());
            if (cheapest != null && cheapest < old.unitPrice()) continue;
            out.add(new Sale(old.itemId(), old.quantity(), old.unitPrice()));
        }
        return out;
    }

    private static Map<Integer, List<Listing>> groupByItem(List<Listing> listings) {
        Map<Integer, List<Listing>> m = new HashMap<>();
        for (Listing l : listings) m.computeIfAbsent(l.itemId(), k -> new ArrayList<>()).add(l);
        return m;
    }
}
