package ahscanner;

import ahscanner.Database.ItemValue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Finds listings priced well under their usual value, on items that actually sell. */
public final class DealFinder {

    public record Deal(Listing listing, ItemValue value, long profit) {
        public double ratio() {
            return (double) listing.unitPrice() / value.marketValue();
        }
    }

    private DealFinder() {}

    public static List<Deal> find(List<Listing> listings, Map<Integer, ItemValue> values, Config cfg) {
        long minProfit = Math.round(cfg.dealMinProfitGold * 10_000);
        List<Deal> deals = new ArrayList<>();
        for (Listing l : listings) {
            ItemValue v = values.get(l.itemId());
            if (v == null || v.snapshots() < cfg.historyMinSnapshots) continue; // not enough history
            if (v.salesPerDay() < cfg.dealMinSalesPerDay) continue;              // doesn't sell
            if (l.unitPrice() > v.marketValue() * cfg.dealRatio) continue;      // not cheap enough
            long resale = Math.round(v.marketValue() * (1 - cfg.ahCut));
            long profit = (resale - l.unitPrice()) * l.quantity();
            if (profit < minProfit) continue;
            deals.add(new Deal(l, v, profit));
        }
        deals.sort(Comparator.comparingLong(Deal::profit).reversed());
        return deals;
    }

    /** Copper to "12g 34s 56c". */
    public static String money(long copper) {
        long g = copper / 10_000, s = (copper / 100) % 100, c = copper % 100;
        if (g > 0) return g + "g " + s + "s";
        if (s > 0) return s + "s " + c + "c";
        return c + "c";
    }
}
