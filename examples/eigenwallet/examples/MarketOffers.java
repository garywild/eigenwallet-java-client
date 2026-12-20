package eigenwallet.examples;

import eigenwallet.client.EigenwalletException;
import eigenwallet.client.TakerCli;

import java.time.Duration;
import java.util.List;

/**
 * All makers that takers can see, cheapest first, with your own ASB marked. Takes about two minutes. Needs the
 * patched swap CLI and an unlocked vault. Asks for the ASB RPC password only to find your own peer id.
 */
public final class MarketOffers {

    private MarketOffers() {
    }

    public static void main(String[] args) {
        String me = null;
        try {
            me = Setup.rpc().peerId();
        } catch (EigenwalletException e) {
            System.out.println("(your ASB is not reachable; it will not be marked: " + e.getMessage() + ")");
        }

        System.out.println("Searching for makers for 120 seconds...");
        List<TakerCli.MakerQuote> sellers = Setup.taker().listSellers(Duration.ofSeconds(120));
        System.out.printf("%-14s %-12s %-14s %s%n", "PRICE BTC/XMR", "MIN BTC", "MAX BTC", "PEER ID");
        boolean found = false;
        for (TakerCli.MakerQuote q : sellers) {
            boolean mine = q.peerId().equals(me);
            found |= mine;
            System.out.printf("%-14s %-12s %-14s %s%s%n", q.price().toPlainString(),
                    q.isAvailable() ? q.minQuantityBtc().toPlainString() : "-",
                    q.isAvailable() ? q.maxQuantityBtc().toPlainString() : "none available",
                    q.peerId(), mine ? "   <== YOU" : "");
        }
        if (me != null && !found) {
            System.out.println();
            System.out.println("Your ASB (" + me + ") is not in the list. Run Health to see why.");
        }
    }
}
