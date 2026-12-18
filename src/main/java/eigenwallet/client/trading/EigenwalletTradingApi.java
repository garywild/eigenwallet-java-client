package eigenwallet.client.trading;

import eigenwallet.client.AsbConfigFile;
import eigenwallet.client.AsbRestarter;
import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.EigenwalletException;
import eigenwallet.client.Units;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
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
 * <p>Limits of the protocol, not of this class:
 * <ul>
 *   <li>Only selling XMR (= buying BTC) is possible. {@link #buyXmr} and {@link #sellBtc} throw
 *       {@link UnsupportedOperationException}: the ASB is always the XMR seller, and the taker CLI can no longer
 *       start swaps (buy XMR in the GUI).</li>
 *   <li>One ASB has one quote, so only one order can be open at a time.</li>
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
    private ScheduledExecutorService scheduler;

    public EigenwalletTradingApi(AsbRpcClient rpc, AsbConfigFile config, AsbRestarter restarter, OrderStore store) {
        this(rpc, config, restarter, store, TradingOptions.defaults(), Clock.systemUTC());
    }

    public EigenwalletTradingApi(AsbRpcClient rpc, AsbConfigFile config, AsbRestarter restarter, OrderStore store,
                                 TradingOptions options, Clock clock) {
        this.rpc = Objects.requireNonNull(rpc);
        this.config = Objects.requireNonNull(config);
        this.restarter = Objects.requireNonNull(restarter);
        this.store = Objects.requireNonNull(store);
        this.options = Objects.requireNonNull(options);
        this.clock = Objects.requireNonNull(clock);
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
     * Sell {@code xmrAmount} XMR for BTC at {@code limitPrice} BTC per XMR or better.
     * The order's BTC target is {@code xmrAmount * limitPrice}.
     */
    public Order sellXmr(BigDecimal xmrAmount, BigDecimal limitPrice) {
        return sellXmr(xmrAmount, limitPrice, options.defaultMinSwapBtc(), options.defaultMaxSwapBtc());
    }

    /** As {@link #sellXmr(BigDecimal, BigDecimal)}, with the single-swap size range in BTC. */
    public Order sellXmr(BigDecimal xmrAmount, BigDecimal limitPrice, BigDecimal minSwapBtc, BigDecimal maxSwapBtc) {
        requirePositive(xmrAmount, "xmrAmount");
        requirePositive(limitPrice, "limitPrice");
        return place(xmrAmount.multiply(limitPrice, MC), limitPrice, minSwapBtc, maxSwapBtc);
    }

    /** Buy {@code btcAmount} BTC with XMR at {@code limitPrice} BTC per XMR or better. Same trade as selling XMR. */
    public Order buyBtc(BigDecimal btcAmount, BigDecimal limitPrice) {
        return buyBtc(btcAmount, limitPrice, options.defaultMinSwapBtc(), options.defaultMaxSwapBtc());
    }

    /** As {@link #buyBtc(BigDecimal, BigDecimal)}, with the single-swap size range in BTC. */
    public Order buyBtc(BigDecimal btcAmount, BigDecimal limitPrice, BigDecimal minSwapBtc, BigDecimal maxSwapBtc) {
        requirePositive(btcAmount, "btcAmount");
        requirePositive(limitPrice, "limitPrice");
        return place(btcAmount, limitPrice, minSwapBtc, maxSwapBtc);
    }

    /**
     * Not possible with eigenwallet: the ASB only sells XMR, and the {@code swap} CLI can no longer start swaps.
     * Buy XMR in the eigenwallet GUI, or use Haveno or BasicSwap for this direction.
     */
    public Order buyXmr(BigDecimal xmrAmount, BigDecimal limitPrice) {
        throw new UnsupportedOperationException("eigenwallet cannot buy XMR through an API: the ASB only sells XMR "
                + "and the swap CLI no longer starts swaps (removed in 3.4.1). Use the GUI, Haveno or BasicSwap.");
    }

    /** Same trade as {@link #buyXmr}; not possible with eigenwallet. */
    public Order sellBtc(BigDecimal btcAmount, BigDecimal limitPrice) {
        return buyXmr(null, limitPrice);
    }

    private synchronized Order place(BigDecimal targetBtc, BigDecimal limitPrice, BigDecimal minSwapBtc,
                                     BigDecimal maxSwapBtc) {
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
    public synchronized Order cancel(UUID orderId) {
        Order order = store.get(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown order " + orderId));
        if (!order.isOpen()) {
            return order; // idempotent: already filled, cancelled or failed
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
        return rpc.getCurrentQuote();
    }

    /** Stops the ASB quoting without any order (max swap size 0), for example when you are not trading. */
    public synchronized void stopQuoting() {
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
        Map<String, AsbRpcClient.Swap> swaps = swapsById();

        for (Order order : store.all()) {
            boolean tracking = order.isOpen()
                    || (order.getStatus() == OrderStatus.CANCELLED && order.getPendingBtcSats() > 0);
            if (!tracking) {
                continue;
            }
            OrderStatus before = order.getStatus();
            long filledBefore = order.getFilledBtcSats();
            long pendingBefore = order.getPendingBtcSats();
            attachAndCount(order, swaps, order.isOpen());

            if (order.getStatus() == OrderStatus.OPEN) {
                if (order.getRemainingBtcSats() < order.getMinSwapSats()) {
                    // target reached (what is left is below one swap): stop quoting
                    stopQuoting();
                    attachAndCount(order, swapsById(), true);
                    order.setStatus(OrderStatus.COMPLETING);
                } else {
                    try {
                        applyQuote(order, false);
                    } catch (EigenwalletException e) {
                        order.setMessage("Repricing failed: " + e.getMessage());
                        LOG.log(System.Logger.Level.WARNING, "Repricing failed for " + order.getId(), e);
                    }
                }
            }
            if (order.getStatus() == OrderStatus.COMPLETING && order.getPendingBtcSats() == 0) {
                order.setStatus(OrderStatus.FILLED);
            }

            if (order.getStatus() != before || order.getFilledBtcSats() != filledBefore
                    || order.getPendingBtcSats() != pendingBefore) {
                save(order);
            } else {
                store.save(order);
            }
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
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "eigenwallet sync failed", e);
            }
        }, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    // ================================================================ internals

    private Optional<Order> liveOrder() {
        return store.all().stream().filter(Order::isOpen).findFirst();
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
        long pending = 0;
        for (String id : order.getSwapIds()) {
            AsbRpcClient.Swap s = swaps.get(id);
            if (s == null) {
                continue;
            }
            switch (SwapOutcome.of(s)) {
                case FILLED -> {
                    filledBtc += s.btcAmountSats();
                    filledXmr += s.xmrAmountPico();
                }
                case PENDING -> pending += s.btcAmountSats();
                case NOT_FILLED -> {
                    // counts for nothing; the amount is available again
                }
            }
        }
        order.setFilledBtcSats(filledBtc);
        order.setFilledXmrPico(filledXmr);
        order.setPendingBtcSats(pending);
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
        LOG.log(System.Logger.Level.INFO, "Restarting ASB with min_buy_btc=" + settings.minBuyBtc()
                + " max_buy_btc=" + settings.maxBuyBtc() + " ask_spread=" + settings.askSpread());
        restarter.restart();
        lastRestart = clock.instant();
        waitUntilReachable();
    }

    private void waitUntilReachable() {
        long deadline = System.nanoTime() + options.restartWaitTimeout().toNanos();
        while (System.nanoTime() < deadline) {
            if (rpc.isReachable()) {
                return;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EigenwalletException("Interrupted while waiting for the ASB", e);
            }
        }
        throw new EigenwalletException("ASB RPC not reachable " + options.restartWaitTimeout() + " after restart");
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
