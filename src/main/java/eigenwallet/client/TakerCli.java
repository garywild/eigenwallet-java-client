package eigenwallet.client;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Thin wrapper around the eigenwallet {@code swap} CLI (the taker side).
 *
 * <p>Since eigenwallet 3.4.1 the CLI can no longer start a swap: {@code buy-xmr} and {@code list-sellers} were
 * removed, so buying XMR only works in the GUI. What the CLI still does is managing swaps you already started:
 * history, resume, cancel-and-refund, balance and withdrawing BTC. Output is returned as text (JSON log lines
 * when {@code json} is on), because the CLI has no structured result format.
 *
 * <p>Do not run these while the GUI has the same data directory open; both take a lock on the swap.
 */
public class TakerCli {

    private final Path binary;
    private final boolean testnet;
    private final Path dataDir;
    private final List<String> electrumUrls;
    private final Duration timeout;

    /**
     * @param binary       path to the {@code swap} binary
     * @param testnet      pass {@code --testnet}
     * @param dataDir      base data directory, or {@code null} for the CLI default
     * @param electrumUrls Electrum servers to use, or empty for the CLI defaults
     */
    public TakerCli(Path binary, boolean testnet, Path dataDir, List<String> electrumUrls) {
        this(binary, testnet, dataDir, electrumUrls, Duration.ofMinutes(10));
    }

    public TakerCli(Path binary, boolean testnet, Path dataDir, List<String> electrumUrls, Duration timeout) {
        this.binary = binary;
        this.testnet = testnet;
        this.dataDir = dataDir;
        this.electrumUrls = List.copyOf(electrumUrls);
        this.timeout = timeout;
    }

    /** Past, ongoing and completed swaps. */
    public String history() {
        return run(List.of("history"), false);
    }

    /** Balance of the internal Bitcoin wallet. */
    public String balance() {
        return run(List.of("balance"), true);
    }

    /** Resume an interrupted swap. Runs until the swap finishes or the timeout expires. */
    public String resume(UUID swapId) {
        return run(List.of("resume", "--swap-id", swapId.toString()), true);
    }

    /**
     * Publish the cancel and refund transactions of a swap, getting your BTC back. Only works once the
     * cancel timelock has expired.
     */
    public String cancelAndRefund(UUID swapId) {
        return run(List.of("cancel-and-refund", "--swap-id", swapId.toString()), true);
    }

    /**
     * Send BTC from the internal wallet.
     *
     * @param amountBtc amount in BTC as the CLI expects it (for example {@code "0.01 BTC"}), or {@code null} to sweep
     */
    public String withdrawBtc(String address, String amountBtc) {
        List<String> args = new ArrayList<>(List.of("withdraw-btc", "--address", address));
        if (amountBtc != null) {
            args.add("--amount");
            args.add(amountBtc);
        }
        return run(args, true);
    }

    private String run(List<String> subcommand, boolean withBitcoin) {
        List<String> cmd = new ArrayList<>();
        cmd.add(binary.toString());
        if (testnet) {
            cmd.add("--testnet");
        }
        if (dataDir != null) {
            cmd.add("-d");
            cmd.add(dataDir.toString());
        }
        cmd.add("--json");
        cmd.addAll(subcommand);
        if (withBitcoin) {
            for (String url : electrumUrls) {
                cmd.add("--electrum-rpc");
                cmd.add(url);
            }
        }
        ProcessRunner.Result result = ProcessRunner.run(cmd, timeout);
        if (result.exitCode() != 0) {
            throw new EigenwalletException("swap " + subcommand.get(0) + " failed (exit " + result.exitCode()
                    + "): " + result.output().strip());
        }
        return result.output();
    }
}
