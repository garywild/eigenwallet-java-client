package eigenwallet.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Wrapper around eigenwallet's {@code swap} CLI (the taker side: buying XMR with BTC).
 *
 * <p>The official CLI can no longer start a swap or list makers ({@code buy-xmr} and {@code list-sellers} were
 * removed in 3.4.1). {@link #startBuyXmr} and {@link #listSellers} need the <b>patched</b> CLI from {@code taker/}
 * in this repository. The other methods work with the official CLI too.
 *
 * <p>Do not run these while the GUI has the same data directory open; both take a lock on the swap.
 */
public class TakerCli {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path binary;
    private final boolean testnet;
    private final Path dataDir;
    private final List<String> electrumUrls;
    private final String moneroNodeUrl;
    private final boolean tor;
    private final Duration timeout;
    private volatile VaultGuard vault;

    /**
     * @param binary       path to the {@code swap} binary
     * @param testnet      pass {@code --testnet}
     * @param dataDir      base data directory, or {@code null} for the CLI default
     * @param electrumUrls Electrum servers to use, or empty for the CLI defaults
     */
    public TakerCli(Path binary, boolean testnet, Path dataDir, List<String> electrumUrls) {
        this(binary, testnet, dataDir, electrumUrls, null, false, Duration.ofMinutes(10));
    }

    /**
     * @param moneroNodeUrl Monero node for {@code buy-xmr} and {@code resume}, or {@code null} for the public pool
     * @param tor           route peer-to-peer traffic over Tor ({@code --enable-tor})
     * @param timeout       time limit for the short commands (not for {@link #startBuyXmr})
     */
    public TakerCli(Path binary, boolean testnet, Path dataDir, List<String> electrumUrls, String moneroNodeUrl,
                    boolean tor, Duration timeout) {
        this.binary = Objects.requireNonNull(binary);
        this.testnet = testnet;
        this.dataDir = dataDir;
        this.electrumUrls = List.copyOf(electrumUrls);
        this.moneroNodeUrl = moneroNodeUrl;
        this.tor = tor;
        this.timeout = timeout;
    }

    /**
     * From now on, every command first checks that the CLI's data directory is inside the unlocked vault, so
     * the CLI never creates or reads keys outside it.
     */
    public TakerCli withVault(VaultGuard vault) {
        this.vault = Objects.requireNonNull(vault);
        return this;
    }

    /** The data directory the CLI uses: {@code dataDir}, or the CLI's default under XDG_DATA_HOME. */
    Path effectiveDataDir() {
        if (dataDir != null) {
            return dataDir;
        }
        String xdg = System.getenv("XDG_DATA_HOME");
        Path base = xdg != null && !xdg.isBlank() ? Path.of(xdg)
                : Path.of(System.getProperty("user.home"), ".local", "share");
        return base.resolve("xmr-btc-swap").resolve("cli");
    }

    private void checkVault() {
        Path dir = effectiveDataDir();
        VaultGuard v = vault;
        if (v != null) {
            v.check(dir);
        }
        checkNotDanglingLink(dir);
    }

    /**
     * Without this the CLI fails with "Error reading the log directory/files" and "File exists (os error 17)" when
     * its data dir is a link into a locked vault. Also makes sure it never starts with fresh keys outside the vault.
     */
    static void checkNotDanglingLink(Path dir) {
        for (Path p = dir.toAbsolutePath(); p != null; p = p.getParent()) {
            if (java.nio.file.Files.isSymbolicLink(p) && !java.nio.file.Files.exists(p)) {
                String target;
                try {
                    target = java.nio.file.Files.readSymbolicLink(p).toString();
                } catch (java.io.IOException e) {
                    target = "?";
                }
                throw new EigenwalletException("Swap CLI data dir " + dir + " is unreachable: " + p + " links to "
                        + target + ", which does not exist. Is the vault locked? Run eigenwallet-unlock.");
            }
        }
    }

    /**
     * What {@code buy-xmr} should do.
     *
     * @param moneroReceiveAddress where the XMR goes
     * @param maxPrice             highest price accepted, BTC per XMR
     * @param maxBtc               lock at most this much BTC, or {@code null} for the whole spendable balance
     * @param changeAddress        BTC change address, or {@code null} to keep change in the internal wallet
     * @param sellerPeerId         only trade with this maker, or {@code null} for any
     * @param rendezvousPoints     where to discover makers; empty for eigenwallet's defaults
     */
    public record BuyXmrRequest(String moneroReceiveAddress, BigDecimal maxPrice, BigDecimal maxBtc,
                                String changeAddress, String sellerPeerId, List<String> rendezvousPoints) {

        public BuyXmrRequest {
            Objects.requireNonNull(moneroReceiveAddress, "moneroReceiveAddress");
            Objects.requireNonNull(maxPrice, "maxPrice");
            rendezvousPoints = rendezvousPoints == null ? List.of() : List.copyOf(rendezvousPoints);
        }

        public static BuyXmrRequest of(String moneroReceiveAddress, BigDecimal maxPrice, BigDecimal maxBtc) {
            return new BuyXmrRequest(moneroReceiveAddress, maxPrice, maxBtc, null, null, List.of());
        }
    }

    /** One entry of {@link #historyEntries()}. */
    public record HistoryEntry(String swapId, String state) {
    }

    /**
     * A maker's quote as found by {@link #listSellers}. Amounts in satoshis; the price is per 1 XMR.
     *
     * @param hasReserveProof the maker proved it holds the XMR for its maximum quantity
     */
    public record MakerQuote(String peerId, String multiaddr, String version, long priceSats,
                             long minQuantitySats, long maxQuantitySats, boolean hasReserveProof) {

        /** Price in BTC per XMR. */
        public BigDecimal price() {
            return Units.satsToBtc(priceSats);
        }

        public BigDecimal minQuantityBtc() {
            return Units.satsToBtc(minQuantitySats);
        }

        public BigDecimal maxQuantityBtc() {
            return Units.satsToBtc(maxQuantitySats);
        }

        /** {@code false} when the maker currently offers nothing (maximum quantity 0). */
        public boolean isAvailable() {
            return maxQuantitySats > 0;
        }
    }

    /**
     * Discovers makers through the rendezvous points and returns their quotes, cheapest first (patched CLI).
     * Takes about {@code discoverFor} plus the time to start Tor and the wallets.
     *
     * @param discoverFor      how long to keep discovering; 60 to 120 seconds finds most makers
     * @param rendezvousPoints where to look; empty for eigenwallet's defaults
     */
    public List<MakerQuote> listSellers(Duration discoverFor, List<String> rendezvousPoints) {
        List<String> args = new ArrayList<>(List.of(
                "list-sellers", "--duration-seconds", Long.toString(Math.max(1, discoverFor.toSeconds()))));
        for (String point : rendezvousPoints) {
            args.add("--rendezvous-point");
            args.add(point);
        }
        addNodeArgs(args, true);
        ProcessRunner.Result result = ProcessRunner.run(command(args), discoverFor.plus(Duration.ofMinutes(10)));
        if (result.exitCode() != 0) {
            throw new EigenwalletException("swap list-sellers failed (exit " + result.exitCode() + "): "
                    + result.output().strip());
        }
        return parseSellers(result.output());
    }

    /** {@link #listSellers(Duration, List)} with eigenwallet's default rendezvous points. */
    public List<MakerQuote> listSellers(Duration discoverFor) {
        return listSellers(discoverFor, List.of());
    }

    /** Reads the last {"sellers":[...]} line of the CLI output. */
    static List<MakerQuote> parseSellers(String output) {
        String[] lines = output.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (!line.startsWith("{") || !line.contains("\"sellers\"")) {
                continue;
            }
            try {
                JsonNode json = MAPPER.readTree(line);
                List<MakerQuote> sellers = new ArrayList<>();
                for (JsonNode s : json.path("sellers")) {
                    sellers.add(new MakerQuote(
                            s.path("peer_id").asText(),
                            s.path("multiaddr").asText(),
                            s.path("version").isNull() ? null : s.path("version").asText(null),
                            s.path("price_sat").asLong(),
                            s.path("min_quantity_sat").asLong(),
                            s.path("max_quantity_sat").asLong(),
                            s.path("has_reserve_proof").asBoolean()));
                }
                sellers.sort(java.util.Comparator.comparingLong(MakerQuote::priceSats));
                return sellers;
            } catch (IOException e) {
                // not the line we look for
            }
        }
        throw new EigenwalletException("No maker list in the CLI output (is this the patched swap CLI?)");
    }

    /**
     * Starts {@code swap buy-xmr} (patched CLI). Returns at once; follow the returned process for the deposit
     * address, the chosen maker and the result.
     */
    public BuyXmrProcess startBuyXmr(BuyXmrRequest request) {
        List<String> args = new ArrayList<>(List.of(
                "buy-xmr",
                "--receive-address", request.moneroReceiveAddress(),
                "--max-price", request.maxPrice().toPlainString()));
        if (request.maxBtc() != null) {
            args.add("--max-btc");
            args.add(request.maxBtc().toPlainString());
        }
        if (request.changeAddress() != null) {
            args.add("--change-address");
            args.add(request.changeAddress());
        }
        if (request.sellerPeerId() != null) {
            args.add("--seller-peer-id");
            args.add(request.sellerPeerId());
        }
        for (String point : request.rendezvousPoints()) {
            args.add("--rendezvous-point");
            args.add(point);
        }
        addNodeArgs(args, true);
        try {
            Process process = new ProcessBuilder(command(args)).redirectErrorStream(true).start();
            return new BuyXmrProcess(process);
        } catch (IOException e) {
            throw new EigenwalletException("Cannot start " + binary + " buy-xmr: " + e.getMessage(), e);
        }
    }

    /** Past, ongoing and completed swaps as raw CLI output. */
    public String history() {
        return run(List.of("history"));
    }

    /** Swaps and their state. Needs the patched CLI, which prints the history as JSON. */
    public List<HistoryEntry> historyEntries() {
        String output = history();
        for (String line : output.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.startsWith("{") || !trimmed.contains("\"swaps\"")) {
                continue;
            }
            try {
                JsonNode json = MAPPER.readTree(trimmed);
                List<HistoryEntry> entries = new ArrayList<>();
                for (JsonNode s : json.path("swaps")) {
                    entries.add(new HistoryEntry(s.path("swap_id").asText(), s.path("state").asText()));
                }
                return entries;
            } catch (IOException e) {
                // try the next line
            }
        }
        throw new EigenwalletException("No swap history in the CLI output (is this the patched swap CLI?)");
    }

    /** Balance of the internal Bitcoin wallet (log output). */
    public String balance() {
        List<String> args = new ArrayList<>(List.of("balance"));
        addNodeArgs(args, false);
        return run(args);
    }

    /** Resume an interrupted swap. Runs until the swap finishes or the timeout expires. */
    public String resume(UUID swapId) {
        List<String> args = new ArrayList<>(List.of("resume", "--swap-id", swapId.toString()));
        addNodeArgs(args, true);
        return run(args);
    }

    /**
     * Publish the cancel and refund transactions of a swap, getting your BTC back. Only works once the
     * cancel timelock has expired.
     */
    public String cancelAndRefund(UUID swapId) {
        List<String> args = new ArrayList<>(List.of("cancel-and-refund", "--swap-id", swapId.toString()));
        addNodeArgs(args, false);
        return run(args);
    }

    /**
     * Send BTC from the internal wallet.
     *
     * @param amount amount with unit as the CLI expects it (for example {@code "0.01 BTC"}), or {@code null} to sweep
     */
    public String withdrawBtc(String address, String amount) {
        List<String> args = new ArrayList<>(List.of("withdraw-btc", "--address", address));
        if (amount != null) {
            args.add("--amount");
            args.add(amount);
        }
        addNodeArgs(args, false);
        return run(args);
    }

    // ---------------------------------------------------------------- internals

    private void addNodeArgs(List<String> args, boolean withMoneroAndTor) {
        for (String url : electrumUrls) {
            args.add("--electrum-rpc");
            args.add(url);
        }
        if (withMoneroAndTor) {
            if (moneroNodeUrl != null) {
                args.add("--monero-node-address");
                args.add(moneroNodeUrl);
            }
            if (tor) {
                args.add("--enable-tor");
            }
        }
    }

    private List<String> command(List<String> subcommand) {
        checkVault();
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
        return cmd;
    }

    private String run(List<String> subcommand) {
        ProcessRunner.Result result = ProcessRunner.run(command(subcommand), timeout);
        if (result.exitCode() != 0) {
            throw new EigenwalletException("swap " + subcommand.get(0) + " failed (exit " + result.exitCode()
                    + "): " + result.output().strip());
        }
        return result.output();
    }
}
