package eigenwallet.client;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * One look at everything that decides whether takers can trade with your ASB: reachable, registered at rendezvous
 * points, Tor onion service, quote, balances, running swaps, and (optionally) whether a newer eigenwallet exists.
 *
 * <pre>
 * System.out.println(AsbHealth.check(rpc, "5.2.0").report());
 * </pre>
 * Each part is fetched separately, so one failing call does not hide the rest. {@link #problems()} lists what needs
 * attention; {@link #notes()} lists things that are fine but worth knowing.
 */
public record AsbHealth(
        Instant checkedAt,
        boolean reachable,
        String peerId,
        AsbRpcClient.Quote quote,
        BigDecimal xmrBalance,
        BigDecimal btcBalance,
        int registeredRendezvousPoints,
        int rendezvousPoints,
        AsbRpcClient.OnionServiceStatus onion,
        List<String> addresses,
        Integer connections,
        Integer unfinishedSwaps,
        String installedVersion,
        String latestVersion,
        List<String> problems,
        List<String> notes) {

    /** Where the ASB itself looks up the latest release (it compares on start and logs a warning). */
    public static final URI LATEST_RELEASE = URI.create("https://github.com/eigenwallet/core/releases/latest");

    private static final int MAX_PROBLEM_TEXT = 160;

    /** {@code true} when nothing in {@link #problems()}. */
    public boolean isHealthy() {
        return problems.isEmpty();
    }

    /** Checks the ASB, without a version check. */
    public static AsbHealth check(AsbRpcClient rpc) {
        return check(rpc, null, null);
    }

    /**
     * Checks the ASB and compares {@code installedVersion} (for example {@code "5.2.0"}) with the latest eigenwallet
     * release on GitHub.
     */
    public static AsbHealth check(AsbRpcClient rpc, String installedVersion) {
        return check(rpc, installedVersion, LATEST_RELEASE);
    }

    static AsbHealth check(AsbRpcClient rpc, String installedVersion, URI latestReleaseUrl) {
        List<String> problems = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        String latest = null;
        if (installedVersion != null && latestReleaseUrl != null) {
            latest = latestRelease(latestReleaseUrl).orElse(null);
            if (latest == null) {
                notes.add("Could not look up the latest eigenwallet version");
            } else if (!stripV(latest).equals(stripV(installedVersion))) {
                problems.add("eigenwallet " + latest + " is available (you run " + installedVersion
                        + "). Read the release notes before updating.");
            }
        }

        try {
            rpc.checkConnection();
        } catch (EigenwalletException e) {
            problems.add(0, e.getMessage());
            return new AsbHealth(Instant.now(), false, null, null, null, null, 0, 0, null, List.of(), null, null,
                    installedVersion, latest, List.copyOf(problems), List.copyOf(notes));
        }

        String peerId = attempt(rpc::peerId, problems, "peer id");

        AsbRpcClient.Quote quote = attempt(rpc::getCurrentQuote, problems, "quote");
        if (quote != null && quote.isZero()) {
            notes.add("Not quoting: max_buy_btc is 0 or there is no free XMR, so takers cannot buy");
        }

        BigDecimal xmr = attempt(rpc::moneroBalanceXmr, problems, "Monero balance");
        BigDecimal btc = attempt(rpc::bitcoinBalanceBtc, problems, "Bitcoin balance");

        List<AsbRpcClient.Registration> regs = attempt(rpc::registrationStatus, problems, "rendezvous registration");
        int total = 0;
        int registered = 0;
        if (regs != null) {
            // the ASB lists each rendezvous point once per connection; count addresses
            Set<String> all = new LinkedHashSet<>();
            Set<String> ok = new LinkedHashSet<>();
            for (AsbRpcClient.Registration r : regs) {
                all.add(r.address());
                if ("Registered".equalsIgnoreCase(r.registration())) {
                    ok.add(r.address());
                }
            }
            total = all.size();
            registered = ok.size();
            if (total > 0 && registered == 0) {
                problems.add("Not registered at any rendezvous point: takers cannot find you");
            } else if (registered < total) {
                notes.add("Registered at " + registered + " of " + total + " rendezvous points");
            }
        }

        AsbRpcClient.OnionServiceStatus onion = attempt(rpc::onionServiceStatus, problems, "onion service");
        List<String> addresses = attempt(rpc::multiaddresses, problems, "addresses");
        if (addresses == null) {
            addresses = List.of();
        }
        boolean onlyOnion = !addresses.isEmpty() && addresses.stream().allMatch(a -> a.contains("/onion3/"));
        if (onion != null) {
            if (!onion.reachable()) {
                problems.add("Tor onion service not reachable (" + onion.state() + ")"
                        + (onlyOnion ? ": your ASB only has an onion address, so no taker can reach it" : ""));
            } else if (onion.problem() != null && !onion.problem().isBlank()) {
                notes.add("Tor onion service " + onion.state() + ": " + shorten(onion.problem())
                        + (onlyOnion ? " (if takers cannot see your offer, restart the ASB)" : ""));
            }
        }

        Integer connections = attempt(rpc::activeConnections, problems, "connections");
        if (connections != null && connections == 0) {
            problems.add("No network connections");
        }

        Integer unfinished = null;
        List<AsbRpcClient.Swap> swaps = attempt(rpc::getSwaps, problems, "swaps");
        if (swaps != null) {
            unfinished = (int) swaps.stream().filter(s -> !s.completed()).count();
            if (unfinished > 0) {
                notes.add(unfinished + " swap(s) running: keep the ASB running and the vault unlocked");
            }
        }

        return new AsbHealth(Instant.now(), true, peerId, quote, xmr, btc, registered, total, onion,
                List.copyOf(addresses), connections, unfinished, installedVersion, latest,
                List.copyOf(problems), List.copyOf(notes));
    }

    /** A readable multi-line summary. */
    public String report() {
        StringBuilder b = new StringBuilder();
        b.append("ASB health (").append(checkedAt).append(")\n");
        if (!reachable) {
            b.append("  NOT REACHABLE\n");
        } else {
            line(b, "Peer id", peerId);
            if (quote != null) {
                line(b, "Quote", quote.price().toPlainString() + " BTC/XMR, swaps "
                        + Units.satsToBtc(quote.minQuantitySats()).toPlainString() + " - "
                        + Units.satsToBtc(quote.maxQuantitySats()).toPlainString() + " BTC");
            }
            line(b, "XMR balance", xmrBalance == null ? null : xmrBalance.toPlainString());
            line(b, "BTC balance", btcBalance == null ? null : btcBalance.toPlainString());
            line(b, "Rendezvous", registeredRendezvousPoints + " of " + rendezvousPoints + " registered");
            if (onion != null) {
                line(b, "Tor onion", onion.state() + (onion.reachable() ? ", reachable" : ", NOT reachable"));
            }
            line(b, "Addresses", String.join(", ", addresses));
            line(b, "Connections", connections == null ? null : connections.toString());
            line(b, "Running swaps", unfinishedSwaps == null ? null : unfinishedSwaps.toString());
        }
        if (installedVersion != null) {
            line(b, "Version", installedVersion + (latestVersion == null ? "" : " (latest " + latestVersion + ")"));
        }
        if (problems.isEmpty()) {
            b.append("  OK: no problems found\n");
        }
        for (String p : problems) {
            b.append("  PROBLEM: ").append(p).append('\n');
        }
        for (String n : notes) {
            b.append("  note: ").append(n).append('\n');
        }
        return b.toString();
    }

    private static void line(StringBuilder b, String label, String value) {
        if (value != null) {
            b.append(String.format("  %-14s %s%n", label + ":", value));
        }
    }

    private interface Call<T> {
        T get();
    }

    private static <T> T attempt(Call<T> call, List<String> problems, String what) {
        try {
            return call.get();
        } catch (EigenwalletException e) {
            problems.add((e.getReason() == EigenwalletException.Reason.NOT_READY ? "ASB not ready yet (" + what
                    + "): " : "Cannot get " + what + ": ") + shorten(e.getMessage()));
            return null;
        }
    }

    private static String shorten(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() <= MAX_PROBLEM_TEXT ? one : one.substring(0, MAX_PROBLEM_TEXT) + "...";
    }

    private static String stripV(String version) {
        return version.startsWith("v") ? version.substring(1) : version;
    }

    /**
     * The latest eigenwallet release, read from the redirect of GitHub's "latest release" page (the same way the
     * ASB does it). Empty when GitHub cannot be reached.
     */
    public static Optional<String> latestRelease() {
        return latestRelease(LATEST_RELEASE);
    }

    static Optional<String> latestRelease(URI url) {
        try {
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(10)).build();
            HttpResponse<Void> response = http.send(
                    HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(15)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            Optional<String> location = response.headers().firstValue("location");
            if (location.isEmpty()) {
                return Optional.empty();
            }
            String path = URI.create(location.get()).getPath();
            String last = path.substring(path.lastIndexOf('/') + 1);
            return last.isBlank() || last.equals("latest") ? Optional.empty() : Optional.of(last);
        } catch (java.io.IOException | IllegalArgumentException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
