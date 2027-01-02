package eigenwallet.client.trading;

import eigenwallet.client.AsbConfigFile;
import eigenwallet.client.AsbRestarter;
import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.BuyXmrProcess;
import eigenwallet.client.EigenwalletException;
import eigenwallet.client.FixedPriceFeed;
import eigenwallet.client.TakerCli;
import eigenwallet.client.Units;
import eigenwallet.client.VaultGuard;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Order-style trading on top of an eigenwallet ASB.
 *
 * <p>eigenwallet has no order book. The ASB (maker) serves one quote to takers: a reference XMR/BTC price
 * from public exchanges plus {@code ask_spread}, for swaps between {@code min_buy_btc} and {@code max_buy_btc}.
 * This class turns that into limit orders:
 * <ul>
 *   <li>{@link #sellXmr} / {@link #buyBtc} store an order and set the ASB's spread and swap size so its quote is
 *       at (or slightly above) your limit price, then restart the ASB.</li>
 *   <li>{@link #sync()} (run it periodically, or call {@link #start(Duration)}) counts the ASB's swaps toward the
 *       order, shrinks the swap size as the order fills, reprices when the market moves, and stops quoting when
 *       the order is filled.</li>
 *   <li>{@link #cancel} stops quoting (max swap size 0). Swaps that already started run to the end.</li>
 * </ul>
 *
 * <p>Buying XMR (= selling BTC) runs on the taker side through the <b>patched</b> {@code swap} CLI (see
 * {@code taker/}), enabled with {@link #withTaker}: {@link #buyXmr} / {@link #sellBtc} start {@code swap buy-xmr},
 * which waits for BTC at the order's deposit address and then swaps with the cheapest maker at or below your limit.
 * Such an order can be cancelled until a maker is chosen; after that the swap runs to the end (or is refunded).
 *
 * <p>Limits of the protocol, not of this class:
 * <ul>
 *   <li>The ASB only sells XMR; buying XMR always goes through someone else's ASB (taker side).</li>
 *   <li>One ASB has one quote, so only one sell order can be open at a time. One buy order at a time, too,
 *       because the swap CLI locks its data directory.</li>
 *   <li>The ASB reads its settings only on start, so each change means a restart (takers can't reach it for a
 *       few minutes). Repricing is therefore throttled; between repricings the quote follows the market, and
 *       {@link TradingOptions#spreadBuffer()} keeps a margin above your limit.</li>
 *   <li>The ASB does not know your order size. Two takers starting a swap at the same moment can together take
 *       more than what is left of the order (at most one extra swap of up to the max swap size).</li>
 * </ul>
 */
public class EigenwalletTradingApi implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(EigenwalletTradingApi.class.getName());
    private static final MathContext MC = MathContext.DECIMAL64;

    private final AsbRpcClient rpc;
    private final AsbConfigFile config;
    private final AsbRestarter restarter;
    private final OrderStore store;
    private final TradingOptions options;
    private final Clock clock;
    private final List<Consumer<Order>> listeners = new CopyOnWriteArrayList<>();

    private Instant lastRestart = Instant.EPOCH;
    /** Sync failures in a row; temporary ones are logged in one line until there are many. */
    private int syncFailures;

    static final String MSG_NOT_READY = "ASB not ready yet: ";
    static final String MSG_REPRICE_FAILED = "Repricing failed: ";
    private static final int QUIET_FAILURES = 5;
    private ScheduledExecutorService scheduler;

    private TakerCli taker;
    private String defaultReceiveAddress;
    private VaultGuard vault;
    private List<java.nio.file.Path> vaultKeyDirs = List.of();
    private final Map<UUID, BuyXmrProcess> takerProcesses = new ConcurrentHashMap<>();
    private FixedPriceFeed fixedPrice;

    public EigenwalletTradingApi(AsbRpcClient rpc, AsbConfigFile config, AsbRestarter restarter, OrderStore store) {
        this(rpc, config, restarter, store, TradingOptions.defaults(), Clock.systemUTC());
    }

    public EigenwalletTradingApi(AsbRpcClient rpc, AsbConfigFile config, AsbRestarter restarter, OrderStore store,
                                 TradingOptions options, Clock clock) {
        // rpc, config and restarter may be null when you only buy XMR (see takerOnly)
        this.rpc = rpc;
        this.config = config;
        this.restarter = restarter;
        this.store = Objects.requireNonNull(store);
        this.options = Objects.requireNonNull(options);
        this.clock = Objects.requireNonNull(clock);
    }

    /** An API that only buys XMR (taker side), without an ASB of your own. */
    public static EigenwalletTradingApi takerOnly(TakerCli taker, String moneroReceiveAddress, OrderStore store) {
        EigenwalletTradingApi api =
                new EigenwalletTradingApi(null, null, null, store, TradingOptions.defaults(), Clock.systemUTC());
        api.withTaker(taker, moneroReceiveAddress);
        return api;
    }

    /**
     * Enables {@link #buyXmr} and {@link #sellBtc} through the patched {@code swap} CLI.
     *
     * @param moneroReceiveAddress default address for the bought XMR
     */
    public synchronized EigenwalletTradingApi withTaker(TakerCli taker, String moneroReceiveAddress) {
        this.taker = Objects.requireNonNull(taker);
        this.defaultReceiveAddress = moneroReceiveAddress;
        if (vault != null) {
            taker.withVault(vault);
        }
        return this;
    }

    /**
     * Refuse to place orders unless the vault is unlocked and {@code keyDirs} (for example the ASB data directory
     * and the swap CLI data directory) are inside it. Also makes the taker CLI check its data directory before
     * every command.
     */
    public synchronized EigenwalletTradingApi requireVault(VaultGuard vault, java.nio.file.Path... keyDirs) {
        this.vault = Objects.requireNonNull(vault);
        this.vaultKeyDirs = List.of(keyDirs);
        if (taker != null) {
            taker.withVault(vault);
        }
        return this;
    }

    /**
     * Sell at one fixed price: the ASB takes its rate from {@code feed} (see {@link FixedPriceFeed#configure}).
     * A sell order then sets the feed to its limit price with {@code ask_spread} 0, so takers pay exactly the
     * limit; no repricing restarts. Stopping to quote (cancel, filled) pauses the feed instead of restarting the
     * ASB, and placing the next order with the same swap sizes needs no restart either.
     */
    public synchronized EigenwalletTradingApi withFixedPrice(FixedPriceFeed feed) {
        this.fixedPrice = Objects.requireNonNull(feed);
        return this;
    }

    private void checkVault() {
        if (vault != null) {
            vault.check(vaultKeyDirs.toArray(java.nio.file.Path[]::new));
        }
    }

    /** The underlying ASB RPC client, for balances, swaps, withdrawals and so on. */
    public AsbRpcClient getRpc() {
        return rpc;
    }

    /** Called after every change to an order (status, fills). */
    public void addListener(Consumer<Order> listener) {
        listeners.add(listener);
    }

    // ================================================================ placing orders

    /**
     * Sell XMR for BTC at {@code limitPrice} BTC per XMR or better, <b>sized in BTC</b>: the order's BTC target is
     * {@code xmrAmount * limitPrice}. The ASB sells at the market price when that is above the limit, so you then
     * receive that BTC target for <i>less</i> than {@code xmrAmount} XMR. Use {@link #sellXmrExact} to sell an exact
     * amount of XMR instead.
     */
    public Order sellXmr(BigDecimal xmrAmount, BigDecimal limitPrice) {
        return sellXmr(xmrAmount, limitPrice, options.defaultMinSwapBtc(), options.defaultMaxSwapBtc());
    }

    /** As {@link #sellXmr(BigDecimal, BigDecimal)}, with the single-swap size range in BTC. */
    public Order sellXmr(BigDecimal xmrAmount, BigDecimal limitPrice, BigDecimal minSwapBtc, BigDecimal maxSwapBtc) {
        requirePositive(xmrAmount, "xmrAmount");
        requirePositive(limitPrice, "limitPrice");
        return place(xmrAmount.multiply(limitPrice, MC), limitPrice, minSwapBtc, maxSwapBtc, 0);
    }

    /**
     * Sell (about) exactly {@code xmrAmount} XMR, never below {@code limitPrice} BTC per XMR. The BTC target follows
     * the market price: on every {@link #sync()} it is recomputed as what is filled plus the XMR still to sell times
     * the ASB's current price. If the price drops between two syncs, a swap can take slightly more XMR than was
     * left (at most the price change since the last sync); the order stops once less than one minimum swap is left.
     */
    public Order sellXmrExact(BigDecimal xmrAmount, BigDecimal limitPrice) {
        return sellXmrExact(xmrAmount, limitPrice, options.defaultMinSwapBtc(), options.defaultMaxSwapBtc());
    }

    /** As {@link #sellXmrExact(BigDecimal, BigDecimal)}, with the single-swap size range in BTC. */
    public Order sellXmrExact(BigDecimal xmrAmount, BigDecimal limitPrice, BigDecimal minSwapBtc,
                              BigDecimal maxSwapBtc) {
        requirePositive(xmrAmount, "xmrAmount");
        requirePositive(limitPrice, "limitPrice");
        requireMaker();
        BigDecimal price = expectedPrice(limitPrice);
        return place(xmrAmount.multiply(price, MC), limitPrice, minSwapBtc, maxSwapBtc, Units.xmrToPico(xmrAmount));
    }

    /** The price a taker will pay once the order is live: the market, or the limit plus buffer if that is higher. */
    private BigDecimal expectedPrice(BigDecimal limitPrice) {
        if (fixedPrice != null) {
            return limitPrice;
        }
        BigDecimal floor = limitPrice.multiply(BigDecimal.ONE.add(options.spreadBuffer()), MC);
        try {
            AsbRpcClient.Quote quote = rpc.getCurrentQuote();
            if (quote.priceSats() > 0) {
                BigDecimal reference = quote.price().divide(BigDecimal.ONE.add(config.read().askSpread()), MC);
                return reference.max(floor);
            }
        } catch (EigenwalletException e) {
            LOG.log(System.Logger.Level.INFO, "No market price yet (" + e.getMessage()
                    + "); sizing the order at the limit price until the next sync");
        }
        return floor;
    }

    /** Buy {@code btcAmount} BTC with XMR at {@code limitPrice} BTC per XMR or better. Same trade as selling XMR. */
    public Order buyBtc(BigDecimal btcAmount, BigDecimal limitPrice) {
        return buyBtc(btcAmount, limitPrice, options.defaultMinSwapBtc(), options.defaultMaxSwapBtc());
    }

    /** As {@link #buyBtc(BigDecimal, BigDecimal)}, with the single-swap size range in BTC. */
    public Order buyBtc(BigDecimal btcAmount, BigDecimal limitPrice, BigDecimal minSwapBtc, BigDecimal maxSwapBtc) {
        requirePositive(btcAmount, "btcAmount");
        requirePositive(limitPrice, "limitPrice");
        return place(btcAmount, limitPrice, minSwapBtc, maxSwapBtc, 0);
    }

    /**
     * Buy about {@code xmrAmount} XMR at {@code limitPrice} BTC per XMR or less (taker side, needs
     * {@link #withTaker}). Spends at most {@code xmrAmount * limitPrice} BTC; at a lower price you get more XMR
     * for that BTC. Send the BTC to the order's {@link Order#getDepositAddress() deposit address} once it appears.
     */
    public Order buyXmr(BigDecimal xmrAmount, BigDecimal limitPrice) {
        return buyXmr(xmrAmount, limitPrice, defaultReceiveAddress);
    }

    /** As {@link #buyXmr(BigDecimal, BigDecimal)}, with the XMR going to {@code moneroReceiveAddress}. */
    public Order buyXmr(BigDecimal xmrAmount, BigDecimal limitPrice, String moneroReceiveAddress) {
        requirePositive(xmrAmount, "xmrAmount");
        requirePositive(limitPrice, "limitPrice");
        return placeTaker(xmrAmount.multiply(limitPrice, MC), limitPrice, moneroReceiveAddress);
    }

    /**
     * Sell {@code btcAmount} BTC for XMR at {@code limitPrice} BTC per XMR or less (taker side, needs
     * {@link #withTaker}). Same trade as {@link #buyXmr}, sized in BTC.
     */
    public Order sellBtc(BigDecimal btcAmount, BigDecimal limitPrice) {
        return sellBtc(btcAmount, limitPrice, defaultReceiveAddress);
    }

    /** As {@link #sellBtc(BigDecimal, BigDecimal)}, with the XMR going to {@code moneroReceiveAddress}. */
    public Order sellBtc(BigDecimal btcAmount, BigDecimal limitPrice, String moneroReceiveAddress) {
        requirePositive(btcAmount, "btcAmount");
        requirePositive(limitPrice, "limitPrice");
        return placeTaker(btcAmount, limitPrice, moneroReceiveAddress);
    }

    private synchronized Order placeTaker(BigDecimal maxBtc, BigDecimal limitPrice, String receiveAddress) {
        if (taker == null) {
            throw new IllegalStateException("Buying XMR needs the patched swap CLI: call withTaker(...) first");
        }
        if (receiveAddress == null || receiveAddress.isBlank()) {
            throw new IllegalArgumentException("A Monero receive address is required");
        }
        checkVault();
        Optional<Order> open = store.all().stream()
                .filter(o -> o.getSide() == OrderSide.BUY_XMR && o.isOpen()).findFirst();
        if (open.isPresent()) {
            throw new IllegalStateException("The swap CLI runs one buy at a time. Order " + open.get().getId()
                    + " is still open.");
        }
        Instant now = clock.instant();
        BigDecimal btc = maxBtc.setScale(8, RoundingMode.DOWN);
        Order order = new Order(UUID.randomUUID(), OrderSide.BUY_XMR, Units.btcToSats(btc),
                Units.btcToSats(limitPrice), 0, 0, now);
        order.setReceiveAddress(receiveAddress);
        order.setStatus(OrderStatus.OPEN);
        order.setMessage("Starting swap CLI");
        save(order);

        BuyXmrProcess process;
        try {
            process = taker.startBuyXmr(TakerCli.BuyXmrRequest.of(receiveAddress, limitPrice, btc));
        } catch (RuntimeException e) {
            order.setStatus(OrderStatus.FAILED);
            order.setMessage(e.getMessage());
            save(order);
            throw e;
        }
        takerProcesses.put(order.getId(), process);
        UUID id = order.getId();
        process.addListener(p -> onTakerUpdate(id, p));
        // The CLI may already have logged something (e.g. the deposit address) before the listener was added.
        onTakerUpdate(id, process);
        return order;
    }

    private synchronized void onTakerUpdate(UUID orderId, BuyXmrProcess p) {
        Order order = store.get(orderId).orElse(null);
        if (order == null) {
            return;
        }
        applyTakerState(order, p);
        save(order);
    }

    /** Copies what the swap CLI reported into the order. */
    static void applyTakerState(Order order, BuyXmrProcess p) {
        if (p.getSwapId() != null) {
            order.setTakerSwapId(p.getSwapId());
        }
        if (p.getDepositAddress() != null) {
            order.setDepositAddress(p.getDepositAddress());
        }
        boolean cancelled = order.getStatus() == OrderStatus.CANCELLED;
        switch (p.getStage()) {
            case STARTING -> order.setMessage("Starting swap CLI");
            case WAITING -> order.setMessage("Waiting for BTC at " + p.getDepositAddress()
                    + " and a maker at or below the limit");
            case SWAPPING -> {
                order.setStatus(OrderStatus.COMPLETING);
                order.setPendingBtcSats(p.getLockedBtcSats());
                order.setMessage("Swapping with " + p.getMakerPeerId() + " at "
                        + Units.satsToBtc(p.getPriceSats()) + " BTC/XMR");
            }
            case FINISHED -> {
                order.setPendingBtcSats(0);
                if (p.isSuccessful()) {
                    order.setStatus(OrderStatus.FILLED);
                    order.setFilledBtcSats(p.getLockedBtcSats());
                    order.setFilledXmrPico(xmrFor(p.getLockedBtcSats(), p.getPriceSats()));
                    order.setMessage("XMR received (" + p.getFinalState() + ")");
                } else {
                    order.setStatus(OrderStatus.FAILED);
                    order.setMessage("Swap ended as: " + p.getFinalState());
                }
            }
            case FAILED -> {
                if (cancelled) {
                    order.setMessage("Cancelled; any BTC stays in the swap CLI's internal wallet");
                } else if (order.getStatus() == OrderStatus.COMPLETING) {
                    order.setMessage(p.getError()); // swap was running: resume it
                } else {
                    order.setStatus(OrderStatus.FAILED);
                    order.setMessage(p.getError());
                }
            }
        }
    }

    /** XMR (piconero) for {@code btcSats} at {@code priceSats} per XMR. */
    static long xmrFor(long btcSats, long priceSats) {
        if (priceSats <= 0) {
            return 0;
        }
        return BigDecimal.valueOf(btcSats).movePointRight(12)
                .divide(BigDecimal.valueOf(priceSats), 0, RoundingMode.DOWN).longValueExact();
    }

    /** The running {@code swap buy-xmr} of a buy order, if it was started by this program instance. */
    public Optional<BuyXmrProcess> getTakerProcess(UUID orderId) {
        return Optional.ofNullable(takerProcesses.get(orderId));
    }

    /**
     * For a buy order whose swap is stuck: publish the cancel and refund transactions so the BTC comes back.
     * Only works once the swap's cancel timelock has expired.
     */
    public String refund(UUID orderId) {
        Order order = store.get(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown order " + orderId));
        if (order.getSide() != OrderSide.BUY_XMR || order.getTakerSwapId() == null) {
            throw new IllegalStateException("Order " + orderId + " has no taker swap to refund");
        }
        return requireTaker().cancelAndRefund(UUID.fromString(order.getTakerSwapId()));
    }

    /** For a buy order whose swap CLI stopped mid-swap: run the swap to the end (blocks). */
    public String resume(UUID orderId) {
        Order order = store.get(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown order " + orderId));
        if (order.getSide() != OrderSide.BUY_XMR || order.getTakerSwapId() == null) {
            throw new IllegalStateException("Order " + orderId + " has no taker swap to resume");
        }
        return requireTaker().resume(UUID.fromString(order.getTakerSwapId()));
    }

    private TakerCli requireTaker() {
        if (taker == null) {
            throw new IllegalStateException("No swap CLI configured: call withTaker(...) first");
        }
        return taker;
    }

    private synchronized Order place(BigDecimal targetBtc, BigDecimal limitPrice, BigDecimal minSwapBtc,
                                     BigDecimal maxSwapBtc, long targetXmrPico) {
        requireMaker();
        checkVault();
        requirePositive(minSwapBtc, "minSwapBtc");
        requirePositive(maxSwapBtc, "maxSwapBtc");
        if (minSwapBtc.compareTo(maxSwapBtc) > 0) {
            throw new IllegalArgumentException("minSwapBtc must not be above maxSwapBtc");
        }
        if (targetBtc.compareTo(minSwapBtc) < 0) {
            throw new IllegalArgumentException("Order of " + targetBtc + " BTC is smaller than the minimum swap of "
                    + minSwapBtc + " BTC");
        }
        Optional<Order> live = liveOrder();
        if (live.isPresent()) {
            throw new IllegalStateException("An ASB has one quote, so only one order can be open. Cancel "
                    + live.get().getId() + " first.");
        }

        Instant now = clock.instant();
        Order order = new Order(UUID.randomUUID(), OrderSide.SELL_XMR, Units.btcToSats(targetBtc),
                Units.btcToSats(limitPrice), Units.btcToSats(minSwapBtc), Units.btcToSats(maxSwapBtc), now);
        order.setTargetXmrPico(targetXmrPico);

        // right after the ASB (re)started it may not quote yet: wait for it rather than fail the order
        waitUntilReady();

        Set<String> existing = new HashSet<>();
        for (AsbRpcClient.Swap s : rpc.getSwaps()) {
            existing.add(s.swapId());
        }
        order.setPreexistingSwapIds(existing);
        store.save(order);

        try {
            applyQuote(order, true);
            order.setStatus(OrderStatus.OPEN);
            order.setMessage(null);
        } catch (RuntimeException e) {
            order.setStatus(OrderStatus.FAILED);
            order.setMessage(e.getMessage());
            save(order);
            throw e;
        }
        save(order);
        return order;
    }

    // ================================================================ cancelling and querying

    /**
     * Cancels an open order: the ASB stops quoting (max swap size 0) and is restarted. Swaps that had already
     * started keep running and are still counted in the order's fills.
     */
    /**
     * Changes the smallest swap of an open sell order, for example to keep fees below a percentage when Bitcoin
     * fees rise. Restarts the ASB only if its swap sizes change. Swaps that already started are not affected.
     * A minimum above the order's largest swap is capped to it.
     */
    public synchronized Order setMinSwap(UUID orderId, BigDecimal minSwapBtc) {
        requireMaker();
        requirePositive(minSwapBtc, "minSwapBtc");
        Order order = store.get(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown order " + orderId));
        if (order.getSide() != OrderSide.SELL_XMR || !order.isOpen()) {
            throw new IllegalStateException("Only an open sell order has a minimum swap: " + order);
        }
        order.setMinSwapSats(Math.min(Units.btcToSats(minSwapBtc.setScale(8, RoundingMode.UP)), order.getMaxSwapSats()));
        save(order);
        if (order.getStatus() == OrderStatus.OPEN) {
            applyQuote(order, false);
        }
        return order;
    }

    public synchronized Order cancel(UUID orderId) {
        Order order = store.get(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown order " + orderId));
        if (!order.isOpen()) {
            return order; // idempotent: already filled, cancelled or failed
        }
        if (order.getSide() == OrderSide.BUY_XMR) {
            return cancelTaker(order);
        }
        Map<String, AsbRpcClient.Swap> before = swapsById();
        attachAndCount(order, before, true);

        boolean stillQuoting = order.getStatus() == OrderStatus.OPEN;
        order.setStatus(OrderStatus.CANCELLED);
        save(order);
        if (stillQuoting) {
            stopQuoting();
            // a swap may have started between the first look and the restart
            attachAndCount(order, swapsById(), true);
            save(order);
        }
        return order;
    }

    private Order cancelTaker(Order order) {
        if (order.getStatus() == OrderStatus.COMPLETING) {
            throw new IllegalStateException("The swap of order " + order.getId() + " is already running and "
                    + "cannot be cancelled. If it gets stuck, call refund() once the cancel timelock has expired.");
        }
        order.setStatus(OrderStatus.CANCELLED);
        order.setMessage("Cancelled; any BTC stays in the swap CLI's internal wallet");
        save(order);
        BuyXmrProcess process = takerProcesses.get(order.getId());
        if (process != null) {
            process.cancel();
        }
        return order;
    }

    /** Orders that are open or completing (target reached, swaps still running). */
    public List<Order> getOpenOrders() {
        return store.all().stream().filter(Order::isOpen)
                .sorted(Comparator.comparing(Order::getCreatedAt)).toList();
    }

    public List<Order> getOrders() {
        return store.all().stream().sorted(Comparator.comparing(Order::getCreatedAt)).toList();
    }

    public Optional<Order> getOrder(UUID orderId) {
        return store.get(orderId);
    }

    /** The quote the ASB currently serves. */
    public AsbRpcClient.Quote getQuote() {
        requireMaker();
        return rpc.getCurrentQuote();
    }

    /** Stops the ASB quoting without any order (max swap size 0), for example when you are not trading. */
    public synchronized void stopQuoting() {
        requireMaker();
        if (fixedPrice != null) {
            fixedPrice.pause("no open order");
            return;
        }
        AsbConfigFile.MakerSettings current = config.read();
        AsbConfigFile.MakerSettings paused =
                new AsbConfigFile.MakerSettings(BigDecimal.ZERO, BigDecimal.ZERO, current.askSpread());
        writeAndRestart(paused);
    }

    // ================================================================ background work

    /**
     * Brings all orders up to date with the ASB: counts swaps, shrinks the swap size as the order fills,
     * reprices when needed and stops quoting once the order is filled.
     */
    public synchronized void sync() {
        int failuresBefore = syncFailures;
        syncTakerOrders();
        if (rpc == null) {
            return;
        }
        Map<String, AsbRpcClient.Swap> swaps = swapsById();

        for (Order order : store.all()) {
            if (order.getSide() != OrderSide.SELL_XMR) {
                continue;
            }
            boolean tracking = order.isOpen()
                    || (order.getStatus() == OrderStatus.CANCELLED && order.getPendingBtcSats() > 0);
            if (!tracking) {
                continue;
            }
            OrderStatus before = order.getStatus();
            long filledBefore = order.getFilledBtcSats();
            long pendingBefore = order.getPendingBtcSats();
            String messageBefore = order.getMessage();
            attachAndCount(order, swaps, order.isOpen());

            if (order.getStatus() == OrderStatus.OPEN) {
                try {
                    if (order.isSizedInXmr()) {
                        retarget(order);
                    }
                    if (order.getRemainingBtcSats() < order.getMinSwapSats()) {
                        // target reached (what is left is below one swap): stop quoting
                        stopQuoting();
                        attachAndCount(order, swapsById(), true);
                        order.setStatus(OrderStatus.COMPLETING);
                    } else {
                        applyQuote(order, false);
                    }
                    clearSyncMessage(order);
                } catch (EigenwalletException e) {
                    onSyncFailure(order, e);
                }
            }
            if (order.getStatus() == OrderStatus.COMPLETING && order.getPendingBtcSats() == 0) {
                order.setStatus(OrderStatus.FILLED);
                clearSyncMessage(order);
            }

            if (order.getStatus() != before || order.getFilledBtcSats() != filledBefore
                    || order.getPendingBtcSats() != pendingBefore
                    || !Objects.equals(order.getMessage(), messageBefore)) {
                save(order);
            } else {
                store.save(order);
            }
        }
        if (syncFailures == failuresBefore) {
            syncFailures = 0; // a clean round: the next temporary failure is quiet again
        }
    }

    /**
     * Buy orders whose swap CLI is not running in this program (for example after a restart of your program):
     * read their state from the CLI's history.
     */
    private void syncTakerOrders() {
        if (taker == null) {
            return;
        }
        List<Order> orphaned = store.all().stream()
                .filter(o -> o.getSide() == OrderSide.BUY_XMR && o.isOpen())
                .filter(o -> !takerProcesses.containsKey(o.getId())
                        || !takerProcesses.get(o.getId()).isAlive())
                .toList();
        if (orphaned.isEmpty()) {
            return;
        }
        List<TakerCli.HistoryEntry> history;
        try {
            history = taker.historyEntries();
        } catch (EigenwalletException e) {
            LOG.log(System.Logger.Level.WARNING, "Cannot read swap CLI history", e);
            return;
        }
        for (Order order : orphaned) {
            if (order.getTakerSwapId() == null) {
                if (!takerProcesses.containsKey(order.getId())) {
                    order.setStatus(OrderStatus.CANCELLED);
                    order.setMessage("Swap CLI no longer running and no swap was started");
                    save(order);
                }
                continue;
            }
            history.stream().filter(h -> h.swapId().equals(order.getTakerSwapId())).findFirst().ifPresent(h -> {
                String state = h.state();
                if (state.contains("xmr is redeemed")) {
                    order.setStatus(OrderStatus.FILLED);
                    if (order.getFilledBtcSats() == 0) {
                        order.setFilledBtcSats(order.getPendingBtcSats());
                    }
                    order.setPendingBtcSats(0);
                    order.setMessage("XMR received (" + state + ")");
                    save(order);
                } else if (state.contains("refunded") || state.contains("punished") || state.contains("amnesty")) {
                    order.setStatus(OrderStatus.FAILED);
                    order.setPendingBtcSats(0);
                    order.setMessage("Swap ended as: " + state);
                    save(order);
                } else {
                    order.setMessage("Swap CLI not running; swap is at '" + state + "'. Call resume(orderId).");
                    store.save(order);
                }
            });
        }
    }

    /** Runs {@link #sync()} every {@code interval} on a background thread. */
    public synchronized void start(Duration interval) {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "eigenwallet-trading-sync");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                sync();
            } catch (EigenwalletException e) {
                logSyncFailure("eigenwallet sync failed", e);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "eigenwallet sync failed", e);
            }
        }, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Stops the background sync. Running {@code swap buy-xmr} processes keep running (a swap must not be
     * interrupted); cancel buy orders first if you want them stopped.
     */
    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    // ================================================================ internals

    private Optional<Order> liveOrder() {
        return store.all().stream().filter(o -> o.getSide() == OrderSide.SELL_XMR && o.isOpen()).findFirst();
    }

    private void requireMaker() {
        if (rpc == null || config == null || restarter == null) {
            throw new IllegalStateException("Selling XMR needs an ASB: construct the API with an AsbRpcClient, "
                    + "AsbConfigFile and AsbRestarter");
        }
    }

    private Map<String, AsbRpcClient.Swap> swapsById() {
        Map<String, AsbRpcClient.Swap> map = new HashMap<>();
        for (AsbRpcClient.Swap s : rpc.getSwaps()) {
            map.put(s.swapId(), s);
        }
        return map;
    }

    /**
     * Recounts an order's fills. With {@code attach}, first adds every swap that is new since the order went
     * live and not yet claimed by another order (only for the live order, or one being cancelled right now).
     */
    void attachAndCount(Order order, Map<String, AsbRpcClient.Swap> swaps, boolean attach) {
        if (attach) {
            Set<String> claimed = new HashSet<>();
            for (Order other : store.all()) {
                claimed.addAll(other.getSwapIds());
            }
            claimed.addAll(order.getSwapIds());
            swaps.values().stream()
                    .filter(s -> !order.getPreexistingSwapIds().contains(s.swapId()))
                    .filter(s -> !claimed.contains(s.swapId()))
                    .sorted(Comparator.comparing(s -> s.startDate() == null ? "" : s.startDate()))
                    .forEach(s -> order.getSwapIds().add(s.swapId()));
        }

        long filledBtc = 0;
        long filledXmr = 0;
        long fees = 0;
        long pending = 0;
        long pendingXmr = 0;
        for (String id : order.getSwapIds()) {
            AsbRpcClient.Swap s = swaps.get(id);
            if (s == null) {
                continue;
            }
            switch (SwapOutcome.of(s)) {
                case FILLED -> {
                    filledBtc += s.btcAmountSats();
                    filledXmr += s.xmrAmountPico();
                    if (s.state() != null && s.state().toLowerCase(java.util.Locale.ROOT).contains("redeemed")) {
                        fees += s.btcRedeemFeeSats();
                    }
                }
                case PENDING -> {
                    pending += s.btcAmountSats();
                    pendingXmr += s.xmrAmountPico();
                }
                case NOT_FILLED -> {
                    // counts for nothing; the amount is available again
                }
            }
        }
        order.setFilledBtcSats(filledBtc);
        order.setFilledXmrPico(filledXmr);
        order.setFilledFeeSats(fees);
        order.setPendingBtcSats(pending);
        order.setPendingXmrPico(pendingXmr);
    }

    /**
     * Sets spread and swap size for the order, restarting the ASB when needed.
     *
     * @param force restart whenever the settings differ (used when placing an order)
     */
    void applyQuote(Order order, boolean force) {
        AsbConfigFile.MakerSettings current = config.read();
        long remaining = order.getRemainingBtcSats();
        long maxSwap = Math.min(order.getMaxSwapSats(), remaining);
        long minSwap = Math.min(order.getMinSwapSats(), maxSwap);
        BigDecimal desiredMax = Units.satsToBtc(maxSwap);
        BigDecimal desiredMin = Units.satsToBtc(minSwap);

        BigDecimal limit = Units.satsToBtc(order.getLimitPriceSats());
        if (fixedPrice != null) {
            // the rate is the limit itself: no spread, no repricing; restart only for a new swap size
            fixedPrice.setPrice(limit);
            if (force) {
                fixedPrice.resume(); // a new order; later syncs leave a pause (for example a fee guard) alone
            }
            if (current.maxBuyBtc().compareTo(desiredMax) != 0 || current.minBuyBtc().compareTo(desiredMin) != 0
                    || current.askSpread().signum() != 0) {
                writeAndRestart(new AsbConfigFile.MakerSettings(desiredMin, desiredMax, BigDecimal.ZERO));
            }
            return;
        }
        BigDecimal target = limit.multiply(BigDecimal.ONE.add(options.spreadBuffer()), MC);

        AsbRpcClient.Quote quote = rpc.getCurrentQuote();
        BigDecimal desiredSpread = current.askSpread();
        boolean urgent = false;
        boolean wanted = false;

        if (quote.priceSats() > 0) {
            BigDecimal price = quote.price();
            BigDecimal reference = price.divide(BigDecimal.ONE.add(current.askSpread()), MC);
            desiredSpread = spreadFor(target, reference);
            if (price.compareTo(limit) < 0) {
                urgent = true; // quoting below the limit: fix now
            } else {
                BigDecimal deviation = price.subtract(target).abs().divide(target, MC);
                wanted = deviation.compareTo(options.repriceTolerance()) > 0;
            }
        } else if (force) {
            LOG.log(System.Logger.Level.WARNING, "ASB has no price yet; keeping ask_spread "
                    + current.askSpread() + " until the next sync");
        }

        if (current.maxBuyBtc().compareTo(desiredMax) > 0) {
            urgent = true; // could sell more than is left of the order
        } else if (current.maxBuyBtc().compareTo(desiredMax) != 0 || current.minBuyBtc().compareTo(desiredMin) != 0) {
            wanted = true;
        }

        boolean throttled = Duration.between(lastRestart, clock.instant()).compareTo(options.minRestartInterval()) < 0;
        if (force || urgent || (wanted && !throttled)) {
            writeAndRestart(new AsbConfigFile.MakerSettings(desiredMin, desiredMax, desiredSpread));
        }
    }

    /** Spread that makes {@code reference * (1 + spread) == target}, clamped to [0, 1]. */
    static BigDecimal spreadFor(BigDecimal target, BigDecimal reference) {
        BigDecimal spread = target.divide(reference, MC).subtract(BigDecimal.ONE);
        if (spread.signum() < 0) {
            spread = BigDecimal.ZERO; // the market is above the limit: sell at market
        }
        if (spread.compareTo(BigDecimal.ONE) > 0) {
            throw new EigenwalletException("Limit price is more than double the market price; the ASB allows "
                    + "an ask_spread of at most 1");
        }
        return spread.setScale(6, RoundingMode.UP).stripTrailingZeros();
    }

    private void writeAndRestart(AsbConfigFile.MakerSettings settings) {
        if (!config.write(settings)) {
            return;
        }
        waitWhileSwapsStart();
        LOG.log(System.Logger.Level.INFO, "Restarting ASB with min_buy_btc=" + settings.minBuyBtc().toPlainString()
                + " max_buy_btc=" + settings.maxBuyBtc().toPlainString() + " ask_spread="
                + settings.askSpread().toPlainString());
        restarter.restart();
        lastRestart = clock.instant();
        waitUntilReady();
    }

    /** ASB swap states between the start of a swap and the taker's BTC being locked. */
    static boolean isBeforeBtcLock(AsbRpcClient.Swap swap) {
        if (swap.completed() || swap.state() == null) {
            return false;
        }
        String state = swap.state().toLowerCase(java.util.Locale.ROOT);
        return state.equals("started") || state.contains("lock transaction in mempool");
    }

    /**
     * A restart right after a swap starts is survivable (the ASB resumes it) but needless risk. Waits, up to
     * {@link TradingOptions#maxRestartDeferral()}, until no swap is between its start and the taker's BTC lock.
     */
    private void waitWhileSwapsStart() {
        long deadline = System.nanoTime() + options.maxRestartDeferral().toNanos();
        boolean logged = false;
        while (true) {
            List<String> starting;
            try {
                starting = rpc.getSwaps().stream().filter(EigenwalletTradingApi::isBeforeBtcLock)
                        .map(AsbRpcClient.Swap::swapId).toList();
            } catch (EigenwalletException e) {
                return; // cannot tell; restart as before
            }
            if (starting.isEmpty()) {
                return;
            }
            if (System.nanoTime() >= deadline) {
                LOG.log(System.Logger.Level.INFO, "Restarting although swap(s) " + starting
                        + " are still waiting for the taker's BTC lock (waited " + options.maxRestartDeferral() + ")");
                return;
            }
            if (!logged) {
                LOG.log(System.Logger.Level.INFO, "Restart postponed: swap(s) " + starting
                        + " just started and wait for the taker's BTC lock");
                logged = true;
            }
            sleep(Math.min(10_000, Math.max(50, options.maxRestartDeferral().toMillis() / 10)));
        }
    }

    /**
     * After a restart: waits until the RPC answers (fails after {@link TradingOptions#restartWaitTimeout()}), then
     * until the ASB can quote again (its Monero wallet needs a moment to sync; if that takes longer than the timeout
     * it only logs, the next sync will pick it up).
     */
    private void waitUntilReady() {
        long deadline = System.nanoTime() + options.restartWaitTimeout().toNanos();
        boolean logged = false;
        while (!rpc.isReachable()) {
            if (!logged) {
                LOG.log(System.Logger.Level.INFO, "Waiting for the ASB to answer (at most "
                        + options.restartWaitTimeout() + ")");
                logged = true;
            }
            if (System.nanoTime() >= deadline) {
                throw new EigenwalletException("ASB RPC did not answer within " + options.restartWaitTimeout()
                        + ". Is the ASB running and the vault unlocked? (systemctl --user status asb)",
                        EigenwalletException.Reason.UNREACHABLE, null, null);
            }
            sleep(2000);
        }
        while (true) {
            try {
                rpc.getCurrentQuote();
                return;
            } catch (EigenwalletException e) {
                if (!e.isTemporary()) {
                    return; // not a start-up problem; sync() will report it
                }
                if (System.nanoTime() >= deadline) {
                    LOG.log(System.Logger.Level.INFO, "ASB cannot quote yet (" + e.getMessage() + "); continuing");
                    return;
                }
                if (!logged) {
                    LOG.log(System.Logger.Level.INFO, "Waiting until the ASB can quote (" + e.getMessage()
                            + "), at most " + options.restartWaitTimeout());
                    logged = true;
                }
            }
            sleep(2000);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EigenwalletException("Interrupted while waiting for the ASB", e);
        }
    }

    /** Recomputes the BTC target of an order sized in XMR from the ASB's current price. */
    private void retarget(Order order) {
        long price;
        if (fixedPrice != null) {
            price = order.getLimitPriceSats();       // a fixed price: the quote is the limit, no need to ask
        } else {
            AsbRpcClient.Quote quote = rpc.getCurrentQuote();
            if (quote.priceSats() <= 0) {
                return;
            }
            price = Math.max(quote.priceSats(), order.getLimitPriceSats());
        }
        long remainingBtc = BigDecimal.valueOf(order.getRemainingXmrPico()).multiply(BigDecimal.valueOf(price))
                .movePointLeft(12).setScale(0, RoundingMode.DOWN).longValueExact();
        order.setTargetBtcSats(order.getFilledBtcSats() + order.getPendingBtcSats() + remainingBtc);
    }

    /** Removes a not-ready or repricing message once things work again. */
    private static void clearSyncMessage(Order order) {
        String m = order.getMessage();
        if (m != null && (m.startsWith(MSG_NOT_READY) || m.startsWith(MSG_REPRICE_FAILED))) {
            order.setMessage(null);
        }
    }

    private void onSyncFailure(Order order, EigenwalletException e) {
        order.setMessage((e.isTemporary() ? MSG_NOT_READY : MSG_REPRICE_FAILED) + e.getMessage());
        logSyncFailure("Repricing order " + order.getId() + " failed", e);
    }

    /** Temporary failures (ASB restarting or syncing) in one line; others, or many in a row, with the details. */
    private void logSyncFailure(String what, EigenwalletException e) {
        syncFailures++;
        if (e.isTemporary() && syncFailures < QUIET_FAILURES) {
            LOG.log(System.Logger.Level.INFO, what + ": " + e.getMessage() + " (will retry)");
        } else {
            LOG.log(System.Logger.Level.WARNING, what + " (" + syncFailures + " time(s) in a row)", e);
        }
    }

    private void save(Order order) {
        order.setUpdatedAt(clock.instant());
        store.save(order);
        for (Consumer<Order> l : listeners) {
            try {
                l.accept(order);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Order listener failed", e);
            }
        }
    }

    private static void requirePositive(BigDecimal value, String name) {
        if (value == null || value.signum() <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }
}
