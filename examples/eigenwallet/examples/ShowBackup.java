package eigenwallet.examples;

import eigenwallet.client.AsbRpcClient;

/**
 * Prints the ASB's Monero seed and Bitcoin descriptor so you can write them on paper.
 *
 * <p>Never paste them anywhere, never save them in a file, never print them on a network printer. Clear the
 * console afterwards. These cover the wallets; a swap that is running needs the vault (see vault-backup.sh).
 */
public final class ShowBackup {

    private ShowBackup() {
    }

    public static void main(String[] args) {
        AsbRpcClient rpc = Setup.rpc();
        AsbRpcClient.MoneroSeed xmr = rpc.moneroSeed();
        System.out.println("=== ASB Monero wallet (write on paper) ===");
        System.out.println("Seed          : " + xmr.seed());
        System.out.println("Restore height: " + xmr.restoreHeight());
        System.out.println();
        System.out.println("=== ASB Bitcoin wallet descriptor (on paper) ===");
        System.out.println(rpc.bitcoinSeedDescriptor());
        System.out.println();
        System.out.println("Done? Clear the console now (right-click > Clear).");
    }
}
