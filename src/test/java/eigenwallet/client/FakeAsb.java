package eigenwallet.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * In-process stand-in for an ASB's JSON-RPC server. Its quote is computed like the real one:
 * reference price * (1 + ask_spread) from the config file, as last loaded by {@link #restart()}.
 */
public final class FakeAsb implements AutoCloseable {

    public static final String PASSWORD = "Str0ng!Passphrase42xx";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;
    private final AsbConfigFile config;

    public volatile BigDecimal referencePrice = new BigDecimal("0.0040");
    public volatile long xmrBalancePico = 50 * Units.PICO_PER_XMR;
    public final List<ObjectNode> swaps = new ArrayList<>();
    public volatile int restarts;
    /** When > 0, get_current_quote answers only after this many milliseconds (a hanging ASB). */
    public volatile long quoteDelayMillis;
    /** When set, get_current_quote answers with this JSON-RPC error message ({@link #quoteErrorsLeft} times). */
    public volatile String quoteError;
    public volatile int quoteErrorsLeft;
    public volatile long btcBalanceSats = 151_375;
    public volatile int refreshes;
    public volatile boolean registered = true;
    public volatile boolean onionReachable = true;
    public volatile String onionProblem;
    public volatile int connections = 2;      // the two rendezvous points; more = takers
    /** Also announce a plain (clearnet) address next to the onion one. */
    public volatile boolean clearnetAddress;
    public volatile String lastAuthHeader;

    private AsbConfigFile.MakerSettings loaded;

    public FakeAsb(Path configPath) throws IOException {
        this.config = new AsbConfigFile(configPath);
        this.loaded = config.read();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastAuthHeader = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] response;
            int status = 200;
            if (!("Bearer " + PASSWORD).equals(lastAuthHeader)) {
                status = 401;
                response = new byte[0];
            } else {
                JsonNode request = MAPPER.readTree(exchange.getRequestBody());
                if (quoteDelayMillis > 0 && "get_current_quote".equals(request.path("method").asText())) {
                    try {
                        Thread.sleep(quoteDelayMillis); // outside the lock: other calls keep working
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                response = handle(request).toString().getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length == 0 ? -1 : response.length);
            if (response.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(response);
                }
            }
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        server.start();
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** What a restart does: reload config.toml. */
    public synchronized void restart() {
        loaded = config.read();
        restarts++;
    }

    public synchronized AsbConfigFile.MakerSettings loaded() {
        return loaded;
    }

    public synchronized long askSats() {
        BigDecimal ask = referencePrice.multiply(BigDecimal.ONE.add(loaded.askSpread()), MathContext.DECIMAL64);
        return ask.movePointRight(8).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    public synchronized ObjectNode addSwap(String id, long btcSats, String state, boolean completed) {
        ObjectNode s = MAPPER.createObjectNode();
        s.put("swap_id", id);
        s.put("start_date", "2026-12-18 10:" + String.format("%02d", swaps.size()) + ":00.0 +00:00:00");
        s.put("state", state);
        s.put("btc_lock_txid", "txid-" + id);
        s.put("btc_amount", btcSats);
        long ask = askSats();
        s.put("xmr_amount", BigDecimal.valueOf(btcSats).divide(BigDecimal.valueOf(ask), 12, RoundingMode.DOWN)
                .movePointRight(12).longValue());
        s.put("exchange_rate", ask);
        s.put("btc_redeem_fee", 500);
        s.put("btc_redeem_address", "bc1qredeem");
        s.put("btc_redeem_txid", "redeem-" + id);
        s.put("btc_punish_txid", "punish-" + id);
        s.put("peer_id", "12D3KooWpeer");
        s.put("completed", completed);
        swaps.add(s);
        return s;
    }

    public synchronized void setSwapState(String id, String state, boolean completed) {
        for (ObjectNode s : swaps) {
            if (s.get("swap_id").asText().equals(id)) {
                s.put("state", state);
                s.put("completed", completed);
            }
        }
    }

    private synchronized ObjectNode handle(JsonNode request) {
        ObjectNode response = MAPPER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", request.get("id"));
        String method = request.path("method").asText();
        ObjectNode result = MAPPER.createObjectNode();
        switch (method) {
            case "check_connection", "refresh_bitcoin_wallet" -> {
                if (method.equals("refresh_bitcoin_wallet")) {
                    refreshes++;
                }
                response.putNull("result");
            }
            case "get_current_quote" -> {
                if (quoteError != null && quoteErrorsLeft > 0) {
                    quoteErrorsLeft--;
                    ObjectNode error = MAPPER.createObjectNode();
                    error.put("code", -32000);
                    error.put("message", quoteError);
                    response.set("error", error);
                    break;
                }
                result.put("price", askSats());
                long max = Units.btcToSats(loaded.maxBuyBtc());
                result.put("min_quantity", max == 0 ? 0 : Units.btcToSats(loaded.minBuyBtc()));
                result.put("max_quantity", max);
                response.set("result", result);
            }
            case "get_swaps" -> {
                ArrayNode arr = MAPPER.createArrayNode();
                swaps.forEach(s -> arr.add(s.deepCopy()));
                response.set("result", arr);
            }
            case "bitcoin_balance" -> {
                result.put("balance", btcBalanceSats);
                response.set("result", result);
            }
            case "peer_id" -> {
                result.put("peer_id", "12D3KooWfake");
                response.set("result", result);
            }
            case "active_connections" -> {
                result.put("connections", connections);
                response.set("result", result);
            }
            case "multiaddresses" -> {
                ArrayNode arr = MAPPER.createArrayNode();
                arr.add("/onion3/fakefakefake:9939");
                if (clearnetAddress) {
                    arr.add("/dns4/maker.example/tcp/9939");
                }
                result.set("multiaddresses", arr);
                response.set("result", result);
            }
            case "registration_status" -> {
                ArrayNode arr = MAPPER.createArrayNode();
                for (String rp : List.of("/dns4/a/tcp/443/wss/p2p/A", "/dns4/a/tcp/443/wss/p2p/A",
                        "/dns4/b/tcp/443/wss/p2p/B")) {
                    ObjectNode r = MAPPER.createObjectNode();
                    r.put("address", rp);
                    r.put("connection", registered ? "Connected" : "Disconnected");
                    r.put("registration", registered ? "Registered" : "RegisterOnceConnected");
                    arr.add(r);
                }
                result.set("registrations", arr);
                response.set("result", result);
            }
            case "onion_service_status" -> {
                result.put("state", onionReachable ? (onionProblem == null ? "Running" : "DegradedReachable")
                        : "Broken");
                result.put("reachable", onionReachable);
                if (onionProblem != null) {
                    result.put("problem", onionProblem);
                } else {
                    result.putNull("problem");
                }
                response.set("result", result);
            }
            case "monero_balance" -> {
                result.put("balance", xmrBalancePico);
                response.set("result", result);
            }
            case "withdraw_btc" -> {
                result.put("amount", request.path("params").get(1).asLong());
                result.put("txid", "withdraw-txid");
                response.set("result", result);
            }
            default -> {
                ObjectNode error = MAPPER.createObjectNode();
                error.put("code", -32601);
                error.put("message", "Method not found");
                response.set("error", error);
            }
        }
        return response;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
