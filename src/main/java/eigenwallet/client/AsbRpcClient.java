package eigenwallet.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Client for the JSON-RPC API of an eigenwallet ASB (the maker daemon).
 *
 * <p>Start the ASB with the RPC server enabled, for example:
 * <pre>
 * asb start --rpc-bind-host 127.0.0.1 --rpc-bind-port 9944 --rpc-auth-file /path/to/rpc-auth
 * </pre>
 * The auth file holds a salted hash of the password (generate it with {@code orchestrator gen-rpc-auth});
 * this client sends the password itself as {@code Authorization: Bearer <password>}.
 *
 * <p>Method names and payloads follow {@code swap-controller-api/src/lib.rs} in eigenwallet/core (5.2.0).
 * BTC amounts are in satoshis, XMR amounts in piconero.
 */
public class AsbRpcClient {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final URI endpoint;
    private final String password;
    private final HttpClient http;
    private final Duration timeout;
    private final AtomicLong ids = new AtomicLong();

    /**
     * @param endpoint for example {@code http://127.0.0.1:9944}
     * @param password the plain RPC password, or {@code null} when the server runs without auth
     */
    public AsbRpcClient(URI endpoint, String password) {
        this(endpoint, password, Duration.ofSeconds(30));
    }

    public AsbRpcClient(URI endpoint, String password, Duration timeout) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.password = password;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** The RPC endpoint this client talks to. */
    public URI getEndpoint() {
        return endpoint;
    }

    // ---------------------------------------------------------------- response types

    /** The quote the ASB is currently serving to takers. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Quote(
            @JsonProperty("price") long priceSats,
            @JsonProperty("min_quantity") long minQuantitySats,
            @JsonProperty("max_quantity") long maxQuantitySats) {

        /** Price in BTC per 1 XMR. */
        public BigDecimal price() {
            return Units.satsToBtc(priceSats);
        }

        /** {@code true} when the ASB currently accepts no swaps (zero quantity). */
        public boolean isZero() {
            return maxQuantitySats == 0;
        }
    }

    /** A swap as stored by the ASB. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Swap(
            @JsonProperty("swap_id") String swapId,
            @JsonProperty("start_date") String startDate,
            @JsonProperty("state") String state,
            @JsonProperty("btc_lock_txid") String btcLockTxid,
            @JsonProperty("btc_amount") long btcAmountSats,
            @JsonProperty("xmr_amount") long xmrAmountPico,
            @JsonProperty("exchange_rate") long exchangeRateSats,
            @JsonProperty("btc_redeem_fee") long btcRedeemFeeSats,
            @JsonProperty("btc_redeem_address") String btcRedeemAddress,
            @JsonProperty("btc_redeem_txid") String btcRedeemTxid,
            @JsonProperty("btc_punish_txid") String btcPunishTxid,
            @JsonProperty("peer_id") String peerId,
            @JsonProperty("completed") boolean completed) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WithdrawResult(@JsonProperty("amount") long amountSats, @JsonProperty("txid") String txid) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MoneroSeed(@JsonProperty("seed") String seed, @JsonProperty("restore_height") long restoreHeight) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Registration(
            @JsonProperty("address") String address,
            @JsonProperty("connection") String connection,
            @JsonProperty("registration") String registration) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OnionServiceStatus(
            @JsonProperty("state") String state,
            @JsonProperty("reachable") boolean reachable,
            @JsonProperty("problem") String problem) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WormholeService(
            @JsonProperty("peer_id") String peerId,
            @JsonProperty("address") String address,
            @JsonProperty("state") String state,
            @JsonProperty("reachable") boolean reachable,
            @JsonProperty("problem") String problem) {
    }

    // ---------------------------------------------------------------- RPC methods

    /** Succeeds when the ASB answers and the password is accepted. */
    public void checkConnection() {
        call("check_connection", null);
    }

    /** Returns {@code true} when {@link #checkConnection()} succeeds. */
    public boolean isReachable() {
        try {
            checkConnection();
            return true;
        } catch (EigenwalletException e) {
            return false;
        }
    }

    /** Bitcoin balance in satoshis as last synced; call {@link #refreshBitcoinWallet()} first for a fresh value. */
    public long bitcoinBalanceSats() {
        return call("bitcoin_balance", null).path("balance").asLong();
    }

    public long moneroBalancePico() {
        return call("monero_balance", null).path("balance").asLong();
    }

    /** The ASB's Monero balance in XMR (total, including amounts that are still locked for 10 blocks). */
    public BigDecimal moneroBalanceXmr() {
        return Units.picoToXmr(moneroBalancePico());
    }

    /**
     * The ASB's Bitcoin balance in BTC. Syncs the Bitcoin wallet first: the ASB does not do that by itself
     * ("Skipping Bitcoin wallet sync"), so without it a recent swap may not show up yet.
     */
    public BigDecimal bitcoinBalanceBtc() {
        refreshBitcoinWallet();
        return Units.satsToBtc(bitcoinBalanceSats());
    }

    public String moneroAddress() {
        return call("monero_address", null).path("address").asText();
    }

    /** Bitcoin wallet descriptor. Contains private key material. */
    public String bitcoinSeedDescriptor() {
        return call("bitcoin_seed", null).path("descriptor").asText();
    }

    /** Monero seed. Contains private key material. */
    public MoneroSeed moneroSeed() {
        return convert(call("monero_seed", null), MoneroSeed.class);
    }

    public List<String> multiaddresses() {
        return convert(call("multiaddresses", null).path("multiaddresses"), new TypeReference<>() { });
    }

    public String peerId() {
        return call("peer_id", null).path("peer_id").asText();
    }

    public int activeConnections() {
        return call("active_connections", null).path("connections").asInt();
    }

    /**
     * Connected peers other than the rendezvous points: in practice takers (asking for a quote or swapping).
     * A taker is only connected for a short while, so 0 at one moment says little; seen now and then means takers
     * do reach the ASB, whatever the Tor onion status says.
     */
    public int takerConnections() {
        int all = activeConnections();
        long rendezvous = registrationStatus().stream()
                .filter(r -> "Connected".equalsIgnoreCase(r.connection()))
                .map(r -> r.address() == null ? "" : r.address().replaceAll(".*/p2p/", ""))
                .distinct().count();
        return (int) Math.max(0, all - rendezvous);
    }

    /** All swaps, oldest first. */
    public List<Swap> getSwaps() {
        return getSwaps(null, null);
    }

    /** Returns {@code limit} swaps starting at {@code offset}, ordered by start time. Both may be {@code null}. */
    public List<Swap> getSwaps(Integer limit, Integer offset) {
        ArrayNode params = MAPPER.createArrayNode();
        params.add(limit == null ? MAPPER.nullNode() : MAPPER.getNodeFactory().numberNode(limit));
        params.add(offset == null ? MAPPER.nullNode() : MAPPER.getNodeFactory().numberNode(offset));
        return convert(call("get_swaps", params), new TypeReference<>() { });
    }

    public List<Registration> registrationStatus() {
        return convert(call("registration_status", null).path("registrations"), new TypeReference<>() { });
    }

    /** Whether to keep (burn) the taker's anti-spam deposit if the swap ends in a refund. */
    public void setBurnOnRefund(UUID swapId, boolean burn) {
        ArrayNode params = MAPPER.createArrayNode();
        params.add(swapId.toString());
        params.add(burn);
        call("set_burn_on_refund", params);
    }

    public void grantMercy(UUID swapId) {
        ArrayNode params = MAPPER.createArrayNode();
        params.add(swapId.toString());
        call("grant_mercy", params);
    }

    public List<WormholeService> wormholeServices() {
        return convert(call("wormhole_services", null).path("services"), new TypeReference<>() { });
    }

    public OnionServiceStatus onionServiceStatus() {
        return convert(call("onion_service_status", null), OnionServiceStatus.class);
    }

    /**
     * Sends BTC from the ASB's internal wallet.
     *
     * @param amountSats amount in satoshis, or {@code null} to sweep the whole balance
     */
    public WithdrawResult withdrawBtc(String address, Long amountSats) {
        ArrayNode params = MAPPER.createArrayNode();
        params.add(address);
        params.add(amountSats == null ? MAPPER.nullNode() : MAPPER.getNodeFactory().numberNode(amountSats));
        return convert(call("withdraw_btc", params), WithdrawResult.class);
    }

    public void setExternalBitcoinRedeemAddress(String address) {
        ArrayNode params = MAPPER.createArrayNode();
        params.add(address);
        call("set_external_bitcoin_redeem_address", params);
    }

    public void clearExternalBitcoinRedeemAddress() {
        call("clear_external_bitcoin_redeem_address", null);
    }

    /** The external redeem address, or {@code null} when none is set. */
    public String getExternalBitcoinRedeemAddress() {
        JsonNode address = call("get_external_bitcoin_redeem_address", null).path("address");
        return address.isNull() || address.isMissingNode() ? null : address.asText();
    }

    public void refreshBitcoinWallet() {
        call("refresh_bitcoin_wallet", null);
    }

    public Quote getCurrentQuote() {
        return convert(call("get_current_quote", null), Quote.class);
    }

    // ---------------------------------------------------------------- transport

    /** Sends one JSON-RPC 2.0 request and returns its {@code result}. */
    protected JsonNode call(String method, JsonNode params) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", ids.incrementAndGet());
        request.put("method", method);
        request.set("params", params == null ? MAPPER.createArrayNode() : params);

        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.toString()));
        if (password != null) {
            builder.header("Authorization", "Bearer " + password);
        }

        HttpResponse<String> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException e) {
            throw new EigenwalletException("ASB not reachable at " + endpoint + " (" + method + "). Is the ASB "
                    + "running and the vault unlocked? Check: systemctl --user status asb",
                    EigenwalletException.Reason.UNREACHABLE, null, e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new EigenwalletException("ASB did not answer " + method + " within " + timeout.toMillis() / 1000.0
                    + " s. It is running but busy, usually still syncing its wallets after a start; wait a few "
                    + "minutes (journalctl --user -u asb -f)", EigenwalletException.Reason.NOT_READY, null, e);
        } catch (IOException e) {
            String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            throw new EigenwalletException("ASB RPC " + method + " failed: " + detail,
                    EigenwalletException.Reason.UNREACHABLE, null, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EigenwalletException("Interrupted during ASB RPC " + method, e);
        }

        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new EigenwalletException("ASB RPC refused the password (HTTP " + response.statusCode()
                    + "). Use the RPC password from gen-rpc-auth, not the vault password.",
                    EigenwalletException.Reason.UNAUTHORIZED, null, null);
        }
        if (response.statusCode() / 100 != 2) {
            throw new EigenwalletException("ASB RPC " + method + " returned HTTP " + response.statusCode()
                    + ": " + response.body());
        }

        JsonNode body;
        try {
            body = MAPPER.readTree(response.body());
        } catch (IOException e) {
            throw new EigenwalletException("ASB RPC " + method + " returned invalid JSON", e);
        }
        JsonNode error = body.get("error");
        if (error != null && !error.isNull()) {
            Integer code = error.has("code") ? error.get("code").asInt() : null;
            String message = error.path("message").asText();
            throw new EigenwalletException("ASB RPC " + method + " error: " + message,
                    isNotReadyMessage(message) ? EigenwalletException.Reason.NOT_READY
                            : EigenwalletException.Reason.RPC_ERROR,
                    code, null);
        }
        return body.path("result");
    }

    /** Errors the ASB gives while it is starting up or its wallets are still syncing. */
    static boolean isNotReadyMessage(String message) {
        String m = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        return m.contains("not synchronized") || m.contains("not synced") || m.contains("still syncing")
                || m.contains("unlocked monero balance") || m.contains("not ready")
                // no rate (yet): right after a start, or while a fixed-price feed is paused or not running
                || m.contains("failed to get latest rate");
    }

    private static <T> T convert(JsonNode node, Class<T> type) {
        try {
            return MAPPER.treeToValue(node, type);
        } catch (IOException e) {
            throw new EigenwalletException("Unexpected ASB response: " + node, e);
        }
    }

    private static <T> T convert(JsonNode node, TypeReference<T> type) {
        try {
            return MAPPER.readValue(MAPPER.treeAsTokens(node), type);
        } catch (IOException e) {
            throw new EigenwalletException("Unexpected ASB response: " + node, e);
        }
    }
}
