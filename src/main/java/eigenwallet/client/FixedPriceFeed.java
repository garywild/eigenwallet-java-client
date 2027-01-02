package eigenwallet.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A price source for your own ASB that always returns one fixed XMR/BTC price, so the ASB quotes exactly that
 * price whatever the market does.
 *
 * <p>The ASB has no setting or RPC call for a fixed price: it takes its rate from exchange feeds and adds
 * {@code ask_spread}. This class serves on {@code 127.0.0.1} what the ASB expects from its HTX feed
 * ({@code /market/detail/merged?symbol=xmrusdt|btcusdt}), with XMR at the price and BTC at 1, so the cross rate is
 * the price. {@link #configure} points the ASB at it and turns the other feeds off.
 *
 * <p>Safe by default: while {@link #pause paused}, or when this process stops, the ASB gets no rate; after
 * {@code price_ticker_validity_duration_secs} ({@link #VALIDITY}, set by {@link #configure}) it has no price and
 * quotes nothing. It never falls back to the market price.
 *
 * <p>Only one process can hold the port, so it also keeps two programs from serving a price at the same time.
 */
public final class FixedPriceFeed implements AutoCloseable {

    public static final int DEFAULT_PORT = 9955;
    /** How long the ASB keeps using the last rate it fetched; so also how long it sells on after a pause. */
    public static final Duration VALIDITY = Duration.ofSeconds(120);

    private static final String PATH = "/market/detail/merged";

    private final HttpServer server;
    private final int port;
    private volatile BigDecimal price;
    private volatile String pauseReason;
    private final AtomicLong requests = new AtomicLong();
    private volatile List<String[]> extraRows = List.of();
    private volatile String extraTitle;
    private volatile Instant lastRequest;

    private FixedPriceFeed(HttpServer server, int port, BigDecimal price, String pauseReason) {
        this.server = server;
        this.port = port;
        this.price = price;
        this.pauseReason = pauseReason;
    }

    /** Starts serving {@code price} (BTC per XMR) on 127.0.0.1:{@value #DEFAULT_PORT}. */
    public static FixedPriceFeed start(BigDecimal price) throws IOException {
        return start(price, DEFAULT_PORT);
    }

    /**
     * Starts the feed.
     *
     * @throws java.net.BindException if the port is taken, usually because another program already serves a price
     */
    public static FixedPriceFeed start(BigDecimal price, int port) throws IOException {
        checkPrice(price);
        return open(price, port, null);
    }

    /** Starts the feed paused: it holds the port but gives the ASB no price. */
    public static FixedPriceFeed startPaused(String reason, int port) throws IOException {
        return open(null, port, Objects.requireNonNull(reason));
    }

    private static FixedPriceFeed open(BigDecimal price, int port, String pauseReason) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        FixedPriceFeed feed = new FixedPriceFeed(server, server.getAddress().getPort(), price, pauseReason);
        server.createContext(PATH, feed::handleTicker);
        server.createContext("/", feed::handleStatus);
        server.setExecutor(Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "fixed-price-feed");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        return feed;
    }

    private static void checkPrice(BigDecimal price) {
        Objects.requireNonNull(price, "price");
        if (price.signum() <= 0 || price.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("Price " + price + " BTC per XMR is not plausible");
        }
    }

    /** The URL to put in {@code price_ticker_rest_url_htx}. */
    public String url() {
        return "http://127.0.0.1:" + port + PATH;
    }

    public int port() {
        return port;
    }

    /** Changes the price; the ASB takes it over within about 10 s plus its quote cache, without a restart. */
    public void setPrice(BigDecimal price) {
        checkPrice(price);
        this.price = price;
    }

    public BigDecimal getPrice() {
        return price;
    }

    /** Stops giving the ASB a price; it quotes nothing once {@link #VALIDITY} has passed. */
    public void pause(String reason) {
        this.pauseReason = Objects.requireNonNull(reason);
    }

    public void resume() {
        if (price == null) {
            throw new IllegalStateException("No price set");
        }
        this.pauseReason = null;
    }

    public boolean isPaused() {
        return pauseReason != null || price == null;
    }

    public String getPauseReason() {
        return pauseReason;
    }

    /**
     * Extra rows for the status page at {@code http://127.0.0.1:<port>/}: label and value pairs, shown in order
     * under {@code title}. Values are shown as text (HTML is escaped). Replace them whenever they change.
     */
    public void setStatus(String title, List<String[]> rows) {
        this.extraTitle = title;
        this.extraRows = List.copyOf(rows);
    }

    /** Price requests by the ASB so far. */
    public long getRequests() {
        return requests.get();
    }

    /** When the ASB last asked, or null. */
    public Instant getLastRequest() {
        return lastRequest;
    }

    @Override
    public void close() {
        server.stop(0);
        ((java.util.concurrent.ExecutorService) server.getExecutor()).shutdownNow();
    }

    private void handleTicker(HttpExchange ex) throws IOException {
        String query = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
        String symbol = query.contains("symbol=xmrusdt") ? "xmrusdt" : query.contains("symbol=btcusdt") ? "btcusdt" : null;
        BigDecimal p = price;
        String body;
        if (symbol == null) {
            body = error("bad-request", "use ?symbol=xmrusdt or ?symbol=btcusdt");
        } else if (isPaused()) {
            body = error("paused", pauseReason == null ? "no price" : pauseReason);
        } else {
            requests.incrementAndGet();
            lastRequest = Instant.now();
            String value = symbol.equals("xmrusdt") ? p.toPlainString() : "1";
            body = "{\"ch\":\"market." + symbol + ".detail.merged\",\"status\":\"ok\",\"ts\":"
                    + System.currentTimeMillis() + ",\"tick\":{\"bid\":[" + value + ",1],\"ask\":[" + value + ",1]}}";
        }
        send(ex, "application/json", body);
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        if (!ex.getRequestURI().getPath().equals("/")) {
            ex.sendResponseHeaders(404, -1);
            ex.close();
            return;
        }
        BigDecimal p = price;
        Instant last = lastRequest;
        String state = isPaused() ? "gepauzeerd: " + escape(pauseReason == null ? "geen prijs" : pauseReason)
                : "actief";
        String html = "<!DOCTYPE html><html lang=\"nl\"><head><meta charset=\"utf-8\"><meta http-equiv=\"refresh\" "
                + "content=\"10\"><title>Vaste prijs</title><style>body{font-family:sans-serif;margin:2em;}"
                + "td{padding:4px 12px 4px 0;vertical-align:top}h2{margin-top:1.5em}</style></head><body><h1>Vaste prijs voor de ASB</h1><table>"
                + "<tr><td>Prijs</td><td><b>" + (p == null ? "-" : p.toPlainString()) + " BTC per XMR</b></td></tr>"
                + "<tr><td>Status</td><td>" + state + "</td></tr>"
                + "<tr><td>Laatste vraag van de ASB</td><td>" + (last == null ? "nog niet" : java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                        .withZone(java.time.ZoneId.systemDefault()).format(last)) + "</td></tr>"
                + "<tr><td>Vragen sinds start</td><td>" + requests.get() + "</td></tr>"
                + "<tr><td>Koersadres</td><td>" + url() + "</td></tr></table>" + extraHtml() + "</body></html>";
        send(ex, "text/html; charset=utf-8", html);
    }

    private String extraHtml() {
        List<String[]> rows = extraRows;
        if (rows.isEmpty()) {
            return "";
        }
        StringBuilder b = new StringBuilder("<h2>" + escape(extraTitle == null ? "Status" : extraTitle) + "</h2><table>");
        for (String[] r : rows) {
            b.append("<tr><td>").append(escape(r.length > 0 ? r[0] : "")).append("</td><td>")
                    .append(escape(r.length > 1 ? r[1] : "")).append("</td></tr>");
        }
        return b.append("</table>").toString();
    }

    private static String error(String code, String message) {
        return "{\"status\":\"error\",\"err-code\":\"" + code + "\",\"err-msg\":\"" + message.replace("\"", "'") + "\"}";
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void send(HttpExchange ex, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    // ---------------------------------------------------------------- ASB configuration

    /**
     * Points the ASB at this feed in its {@code config.toml} ({@code [maker]}): only the HTX feed on, at
     * {@link #url()}, the other feeds and Exolix off, and {@link #VALIDITY}. The first time it keeps a copy as
     * {@code config.toml.before-fixed-price}. Returns true if the file changed; the ASB then needs a restart.
     */
    public boolean configure(Path toml) throws IOException {
        Map<String, String> want = new LinkedHashMap<>();
        want.put("price_ticker_source_kraken_enabled", "false");
        want.put("price_ticker_source_bitfinex_enabled", "false");
        want.put("price_ticker_source_hyperliquid_enabled", "false");
        want.put("price_ticker_source_htx_enabled", "true");
        want.put("price_ticker_rest_url_htx", "\"" + url() + "\"");
        want.put("price_ticker_validity_duration_secs", Long.toString(VALIDITY.toSeconds()));

        List<String> lines = new ArrayList<>(Files.readAllLines(toml));
        int header = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).strip().equals("[maker]")) {
                header = i;
                break;
            }
        }
        if (header < 0) {
            throw new IllegalStateException("No [maker] section in " + toml);
        }
        int end = lines.size();
        for (int i = header + 1; i < lines.size(); i++) {
            if (lines.get(i).strip().startsWith("[")) {
                end = i;
                break;
            }
        }
        boolean changed = false;
        for (int i = header + 1; i < end; i++) {
            if (lines.get(i).strip().startsWith("price_ticker_source_exolix_api_key")) {
                lines.set(i, "# " + lines.get(i) + "   # off: fixed price");
                changed = true;
            }
        }
        for (Map.Entry<String, String> e : want.entrySet()) {
            Pattern key = Pattern.compile("^\\s*" + Pattern.quote(e.getKey()) + "\\s*=\\s*([^#]*?)\\s*(#.*)?$");
            boolean found = false;
            for (int i = header + 1; i < end; i++) {
                Matcher m = key.matcher(lines.get(i));
                if (m.matches()) {
                    found = true;
                    if (!m.group(1).equals(e.getValue())) {
                        lines.set(i, e.getKey() + " = " + e.getValue());
                        changed = true;
                    }
                }
            }
            if (!found) {
                lines.add(header + 1, e.getKey() + " = " + e.getValue());
                end++;
                changed = true;
            }
        }
        if (changed) {
            Path copy = toml.resolveSibling(toml.getFileName() + ".before-fixed-price");
            if (!Files.exists(copy)) {
                Files.copy(toml, copy);
            }
            Files.write(toml, lines);
        }
        return changed;
    }

    /**
     * Waits until the ASB quotes this feed's price (its rate, without {@code ask_spread}). After a start the ASB
     * needs its wallets synced and fetches the rate only every few seconds to a minute.
     *
     * @param progress told about once a minute why it is not there yet; may be null
     * @return true once the ASB uses the price, false after {@code timeout}
     */
    public boolean awaitAsb(AsbRpcClient rpc, AsbConfigFile config, Duration timeout, Consumer<String> progress)
            throws InterruptedException {
        long start = System.nanoTime();
        long deadline = start + timeout.toNanos();
        long nextReport = start + Duration.ofMinutes(1).toNanos();
        String last = "";
        while (System.nanoTime() < deadline) {
            if (progress != null && System.nanoTime() >= nextReport && !last.isEmpty()) {
                progress.accept(last);
                nextReport += Duration.ofMinutes(1).toNanos();
            }
            try {
                AsbRpcClient.Quote q = rpc.getCurrentQuote();
                BigDecimal rate = q.price().divide(BigDecimal.ONE.add(config.read().askSpread()), 8, RoundingMode.HALF_UP);
                BigDecimal p = price;
                if (q.priceSats() > 0 && p != null && rate.subtract(p).abs().compareTo(new BigDecimal("0.00000002")) <= 0) {
                    return true;
                }
                last = q.priceSats() == 0 ? "the ASB quotes nothing yet" : "the ASB quotes " + rate.toPlainString()
                        + " instead of " + (p == null ? "-" : p.toPlainString());
            } catch (EigenwalletException e) {
                last = e.getMessage();
            }
            Thread.sleep(5_000);
        }
        if (progress != null && !last.isEmpty()) {
            progress.accept(last);
        }
        return false;
    }
}
