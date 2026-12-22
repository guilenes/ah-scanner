package ahscanner;

import ahscanner.DealFinder.Deal;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

/** Prints deals and, if a webhook is set, posts them to Discord. */
public final class Notifier {
    private static final int MAX_PER_MESSAGE = 10;
    private final String webhook;
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    public Notifier(String webhook) {
        this.webhook = webhook;
    }

    public void send(int houseId, List<Deal> deals) {
        if (deals.isEmpty()) return;
        for (int i = 0; i < deals.size(); i += MAX_PER_MESSAGE) {
            StringBuilder sb = new StringBuilder();
            if (i == 0) sb.append("**").append(deals.size()).append(" deal(s) in house ").append(houseId).append("**\n");
            for (Deal d : deals.subList(i, Math.min(deals.size(), i + MAX_PER_MESSAGE))) {
                sb.append(line(d)).append('\n');
            }
            String msg = sb.toString();
            System.out.print(msg);
            post(msg);
        }
    }

    private static String line(Deal d) {
        Listing l = d.listing();
        return String.format("Item %d x%d at %s each (%.0f%% of %s), ~%.1f sold/day -> profit ~%s  <https://www.wowhead.com/forever/item=%d>",
                l.itemId(), l.quantity(), DealFinder.money(l.unitPrice()), d.ratio() * 100,
                DealFinder.money(d.value().marketValue()), d.value().salesPerDay(),
                DealFinder.money(d.profit()), l.itemId());
    }

    private void post(String content) {
        if (webhook.isEmpty()) return;
        try {
            String body = json.writeValueAsString(Map.of("content", content));
            HttpRequest req = HttpRequest.newBuilder(URI.create(webhook))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 300) System.err.println("Discord webhook: HTTP " + r.statusCode());
            Thread.sleep(500); // stay under Discord's rate limit
        } catch (Exception e) {
            System.err.println("Discord webhook failed: " + e.getMessage());
        }
    }
}
