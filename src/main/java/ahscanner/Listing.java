package ahscanner;

/**
 * One auction listing, normalised.
 * Prices are in copper. unitPrice is the buyout price of one unit.
 */
public record Listing(long auctionId, int itemId, int quantity, long unitPrice, String timeLeft) {

    /** Total buyout of the whole listing. */
    public long totalPrice() {
        return unitPrice * quantity;
    }
}
