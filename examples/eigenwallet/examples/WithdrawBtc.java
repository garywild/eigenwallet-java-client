package eigenwallet.examples;

import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.Units;

import java.math.BigDecimal;
import java.util.Scanner;

/**
 * Sends BTC from the ASB's wallet to an address of your own wallet. Asks you to confirm by typing the last
 * 6 characters of the address.
 *
 * <p>Arguments: {@code <address> [amount in BTC]}; without an amount the whole balance is sent (minus the fee).
 *
 * <p>To have future swaps pay straight into your own wallet instead, see {@link RedeemAddress}.
 */
public final class WithdrawBtc {

    private WithdrawBtc() {
    }

    public static void main(String[] args) {
        if (args.length < 1) {
            System.out.println("Usage: WithdrawBtc <your bitcoin address> [amount in BTC]");
            return;
        }
        String address = args[0].strip();
        Long sats = args.length > 1 ? Units.btcToSats(new BigDecimal(args[1])) : null;

        AsbRpcClient rpc = Setup.rpc();
        BigDecimal balance = rpc.bitcoinBalanceBtc();
        System.out.println("BTC on the ASB: " + balance.toPlainString());
        System.out.println("Send " + (sats == null ? "EVERYTHING (minus the network fee)"
                : Units.satsToBtc(sats).toPlainString() + " BTC") + " to " + address);
        String tail = address.substring(Math.max(0, address.length() - 6));
        System.out.print("Check the address in your own wallet. Type its last 6 characters to send: ");
        String typed = new Scanner(System.in).nextLine().strip();
        if (!typed.equals(tail)) {
            System.out.println("Does not match; nothing sent.");
            return;
        }
        AsbRpcClient.WithdrawResult r = rpc.withdrawBtc(address, sats);
        System.out.println("Sent " + Units.satsToBtc(r.amountSats()).toPlainString() + " BTC, txid " + r.txid());
    }
}
