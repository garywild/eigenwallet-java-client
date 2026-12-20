package eigenwallet.examples;

import eigenwallet.client.AsbRpcClient;

/**
 * Shows, sets or clears the address the ASB pays swap proceeds to. With an address of your own wallet set, the
 * BTC of future swaps goes straight there instead of staying on the ASB.
 *
 * <p>Arguments: none (show), {@code <address>} (set), or {@code clear}.
 */
public final class RedeemAddress {

    private RedeemAddress() {
    }

    public static void main(String[] args) {
        AsbRpcClient rpc = Setup.rpc();
        if (args.length == 1 && args[0].equals("clear")) {
            rpc.clearExternalBitcoinRedeemAddress();
        } else if (args.length == 1) {
            rpc.setExternalBitcoinRedeemAddress(args[0].strip());
        }
        String current = rpc.getExternalBitcoinRedeemAddress();
        System.out.println(current == null ? "No own redeem address: swap proceeds stay in the ASB's wallet."
                : "Swap proceeds go to: " + current);
    }
}
