package eigenwallet.client.trading;

import eigenwallet.client.AsbConfigFile;
import eigenwallet.client.AsbRpcClient;
import eigenwallet.client.FakeAsb;
import eigenwallet.client.TestConfigs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EigenwalletTradingApiTest {

    @TempDir
    Path dir;

    private FakeAsb asb;
    private AsbConfigFile config;
    private MutableClock clock;
    private EigenwalletTradingApi api;

    @BeforeEach
    void setUp() throws Exception {
        Path configPath = TestConfigs.write(dir);
        asb = new FakeAsb(configPath);
        config = new AsbConfigFile(configPath);
        clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));
        api = newApi();
    }

    private EigenwalletTradingApi newApi() {
        return new EigenwalletTradingApi(new AsbRpcClient(asb.uri(), FakeAsb.PASSWORD), config, asb::restart,
                new OrderStore(dir.resolve("orders.json")),
                TradingOptions.defaults().withRestartWaitTimeout(Duration.ofSeconds(5)), clock);
    }

    @AfterEach
    void tearDown() {
        api.close();
        asb.close();
    }

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, bd(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    @Test
    void sellXmrSetsQuoteAtLimitPlusBuffer() {
        Order order = api.sellXmr(bd("1"), bd("0.0042"));

        assertEquals(OrderStatus.OPEN, order.getStatus());
        assertNum("0.0042", order.getTargetBtc());
        assertEquals(1, asb.restarts);
        // reference 0.0040; target price 0.0042 * 1.003 = 0.0042126 -> spread 0.05315
        assertNum("0.05315", asb.loaded().askSpread());
        assertNum("0.0042", asb.loaded().maxBuyBtc());
        assertNum("0.001", asb.loaded().minBuyBtc());
        AsbRpcClient.Quote q = api.getQuote();
        assertTrue(q.price().compareTo(bd("0.0042")) >= 0, "quote " + q.price() + " below limit");
        assertEquals(List.of(order.getId()), api.getOpenOrders().stream().map(Order::getId).toList());
    }

    @Test
    void buyBtcUsesBtcAmountAsTarget() {
        Order order = api.buyBtc(bd("0.01"), bd("0.0041"), bd("0.002"), bd("0.004"));
        assertNum("0.01", order.getTargetBtc());
        assertNum("0.004", asb.loaded().maxBuyBtc());
        assertNum("0.002", asb.loaded().minBuyBtc());
    }

    @Test
    void marketAboveLimitSellsAtMarket() {
        api.sellXmr(bd("1"), bd("0.0030"));
        assertNum("0", asb.loaded().askSpread());
    }

    @Test
    void fillsShrinkSwapSizeAndCompleteTheOrder() {
        asb.addSwap("old", 3_000_000, "btc is redeemed", true); // before the order: never counted
        Order order = api.sellXmr(bd("1"), bd("0.0042"));

        asb.addSwap("s1", 200_000, "btc is locked", false);
        api.sync();
        order = api.getOrder(order.getId()).orElseThrow();
        assertEquals(List.of("s1"), order.getSwapIds());
        assertEquals(200_000, order.getPendingBtcSats());
        assertEquals(220_000, order.getRemainingBtcSats());
        // max swap was 0.0042 > what is left: urgent restart even though one just happened
        assertNum("0.0022", asb.loaded().maxBuyBtc());

        asb.setSwapState("s1", "btc is redeemed", true);
        asb.addSwap("s2", 220_000, "xmr is locked", false);
        api.sync();
        order = api.getOrder(order.getId()).orElseThrow();
        assertEquals(200_000, order.getFilledBtcSats());
        assertEquals(OrderStatus.COMPLETING, order.getStatus());
        assertNum("0", asb.loaded().maxBuyBtc());

        asb.setSwapState("s2", "btc is redeemed", true);
        api.sync();
        order = api.getOrder(order.getId()).orElseThrow();
        assertEquals(OrderStatus.FILLED, order.getStatus());
        assertEquals(420_000, order.getFilledBtcSats());
        assertTrue(order.getFilledXmrPico() > 0);
        assertTrue(api.getOpenOrders().isEmpty());
    }

    @Test
    void abortedSwapFreesItsAmountAgain() {
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        asb.addSwap("s1", 200_000, "btc is locked", false);
        api.sync();
        asb.setSwapState("s1", "safely aborted", true);
        api.sync();
        order = api.getOrder(order.getId()).orElseThrow();
        assertEquals(0, order.getFilledBtcSats());
        assertEquals(0, order.getPendingBtcSats());
        assertEquals(420_000, order.getRemainingBtcSats());
        assertEquals(OrderStatus.OPEN, order.getStatus());
    }

    @Test
    void cancelStopsQuotingAndIsIdempotent() {
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        asb.addSwap("s1", 100_000, "btc is locked", false);

        Order cancelled = api.cancel(order.getId());
        assertEquals(OrderStatus.CANCELLED, cancelled.getStatus());
        assertNum("0", asb.loaded().maxBuyBtc());
        assertTrue(api.getQuote().isZero());
        assertEquals(List.of("s1"), cancelled.getSwapIds());

        int restarts = asb.restarts;
        api.cancel(order.getId());
        assertEquals(restarts, asb.restarts);
        assertTrue(api.getOpenOrders().isEmpty());

        // the running swap still finishes and is counted
        asb.setSwapState("s1", "btc is redeemed", true);
        api.sync();
        assertEquals(100_000, api.getOrder(order.getId()).orElseThrow().getFilledBtcSats());
    }

    @Test
    void priceDropBelowLimitRepricesImmediately() {
        api.sellXmr(bd("1"), bd("0.0042"));
        int restarts = asb.restarts;
        asb.referencePrice = bd("0.0038"); // quote now 0.0038 * 1.05315 = 0.00400 < limit
        api.sync();
        assertEquals(restarts + 1, asb.restarts);
        assertTrue(api.getQuote().price().compareTo(bd("0.0042")) >= 0);
    }

    @Test
    void priceRiseRepricesOnlyAfterTheThrottle() {
        api.sellXmr(bd("1"), bd("0.0042"));
        int restarts = asb.restarts;
        asb.referencePrice = bd("0.0044"); // quote far above target: wanted, not urgent
        api.sync();
        assertEquals(restarts, asb.restarts);

        clock.advance(Duration.ofMinutes(16));
        api.sync();
        assertEquals(restarts + 1, asb.restarts);
        assertNum("0", asb.loaded().askSpread()); // market above limit + buffer
    }

    @Test
    void onlyOneOpenOrder() {
        api.sellXmr(bd("1"), bd("0.0042"));
        assertThrows(IllegalStateException.class, () -> api.sellXmr(bd("1"), bd("0.0043")));
    }

    @Test
    void buyingXmrNeedsTheTakerCli() {
        assertThrows(IllegalStateException.class, () -> api.buyXmr(bd("1"), bd("0.004")));
        assertThrows(IllegalStateException.class, () -> api.sellBtc(bd("0.004"), bd("0.004")));
    }

    @Test
    void ordersSurviveARestartOfTheProgram() {
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        try (EigenwalletTradingApi again = newApi()) {
            Order loaded = again.getOrder(order.getId()).orElseThrow();
            assertEquals(OrderStatus.OPEN, loaded.getStatus());
            assertEquals(order.getLimitPriceSats(), loaded.getLimitPriceSats());
            assertEquals(order.getPreexistingSwapIds(), loaded.getPreexistingSwapIds());
        }
    }

    @Test
    void tooSmallOrderIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> api.buyBtc(bd("0.0005"), bd("0.004")));
    }

    @Test
    void listenersSeeChanges() {
        List<Order> seen = new java.util.ArrayList<>();
        api.addListener(seen::add);
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        assertTrue(seen.stream().anyMatch(o -> o.getStatus() == OrderStatus.OPEN));
        assertSame(order, seen.get(seen.size() - 1));
    }

    @Test
    void spreadIsClampedAtZero() {
        assertNum("0", EigenwalletTradingApi.spreadFor(bd("0.003"), bd("0.004")));
        assertNum("0.05", EigenwalletTradingApi.spreadFor(bd("0.0042"), bd("0.004")));
    }

    @Test
    void notReadyMessageIsClearedOnceTheAsbWorksAgain() {
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        asb.quoteError = "Failed to compute quote: Failed to get unlocked Monero balance";
        asb.quoteErrorsLeft = 1;
        api.sync();
        String message = api.getOrder(order.getId()).orElseThrow().getMessage();
        assertTrue(message != null && message.startsWith(EigenwalletTradingApi.MSG_NOT_READY), "message " + message);

        api.sync();
        assertNull(api.getOrder(order.getId()).orElseThrow().getMessage());
    }

    @Test
    void placingWaitsWhileTheAsbIsStillSyncing() {
        asb.quoteError = "Failed to compute quote: Wallet is not synchronized";
        asb.quoteErrorsLeft = 1;
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        assertEquals(OrderStatus.OPEN, order.getStatus());
        assertEquals(0, asb.quoteErrorsLeft);
    }

    @Test
    void restartWaitsUntilTheAsbCanQuoteAgain() {
        api.sellXmr(bd("1"), bd("0.0042"));
        asb.quoteError = "Failed to compute quote: Wallet is not synchronized";
        asb.quoteErrorsLeft = 1; // the first quote after the restart fails, like right after a real restart
        long start = System.nanoTime();
        api.stopQuoting();
        assertEquals(0, asb.quoteErrorsLeft, "the API should have retried the quote");
        assertTrue(System.nanoTime() - start >= 1_000_000_000L, "should have waited for the ASB");
    }

    @Test
    void sellXmrExactFollowsTheMarketPrice() {
        // market 0.0040 is above the limit 0.0030: sell 1 XMR at market, i.e. for about 0.0040 BTC
        Order order = api.sellXmrExact(bd("1"), bd("0.0030"));
        assertEquals(1_000_000_000_000L, order.getTargetXmrPico());
        assertEquals(400_000, order.getTargetBtcSats());
        assertNum("0", asb.loaded().askSpread());

        asb.addSwap("s1", 200_000, "btc is redeemed", true); // 0.5 XMR at 0.0040
        asb.referencePrice = bd("0.0050");                  // market rises
        clock.advance(Duration.ofMinutes(16));
        api.sync();
        order = api.getOrder(order.getId()).orElseThrow();
        // 0.5 XMR left at 0.0050 = 0.0025 BTC, plus 0.002 filled
        assertEquals(450_000, order.getTargetBtcSats());
        assertEquals(500_000_000_000L, order.getRemainingXmrPico());
        assertNum("0.0025", asb.loaded().maxBuyBtc());
    }

    @Test
    void sellXmrExactStopsWhenTheXmrIsSold() {
        Order order = api.sellXmrExact(bd("1"), bd("0.0030"));
        asb.addSwap("s1", 400_000, "btc is redeemed", true);
        api.sync();
        order = api.getOrder(order.getId()).orElseThrow();
        assertEquals(OrderStatus.FILLED, order.getStatus());
        assertNum("0", asb.loaded().maxBuyBtc());
    }

    @Test
    void netProceedsSubtractTheRedeemFee() {
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        asb.addSwap("s1", 420_000, "btc is redeemed", true); // fake redeem fee: 500 sat
        api.sync();
        order = api.getOrder(order.getId()).orElseThrow();
        assertEquals(500, order.getFilledFeeSats());
        assertNum("0.004195", order.getFilledNetBtc());
        assertTrue(order.getNetAveragePrice().compareTo(order.getAveragePrice()) < 0);
        assertTrue(order.toString().contains("net 0.00419500 BTC"), order.toString());
    }

    @Test
    void amountsArePrintedWithoutExponent() {
        Order order = api.sellXmr(bd("1"), bd("0.0042"));
        String text = order.toString();
        assertTrue(text.contains("filled=0.00000000 BTC / 0.000000000000 XMR"), text);
        assertFalse(text.contains("E-"), text);
    }

    @Test
    void restartWaitsWhileASwapIsBeforeTheBtcLock() {
        try (EigenwalletTradingApi slow = new EigenwalletTradingApi(new AsbRpcClient(asb.uri(), FakeAsb.PASSWORD),
                config, asb::restart, new OrderStore(dir.resolve("orders2.json")),
                TradingOptions.defaults().withRestartWaitTimeout(Duration.ofSeconds(5))
                        .withMaxRestartDeferral(Duration.ofSeconds(2)), clock)) {
            asb.addSwap("s1", 100_000, "started", false);
            new Thread(() -> {
                try {
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                asb.setSwapState("s1", "btc is locked", false);
            }).start();
            long start = System.nanoTime();
            slow.stopQuoting();
            long waitedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(waitedMs >= 600, "restart should wait for the BTC lock, waited " + waitedMs + " ms");
            assertTrue(waitedMs < 2_000, "should restart once the BTC is locked, waited " + waitedMs + " ms");
            assertEquals(1, asb.restarts);
        }
    }

    @Test
    void restartWaitIsCapped() {
        try (EigenwalletTradingApi slow = new EigenwalletTradingApi(new AsbRpcClient(asb.uri(), FakeAsb.PASSWORD),
                config, asb::restart, new OrderStore(dir.resolve("orders2.json")),
                TradingOptions.defaults().withRestartWaitTimeout(Duration.ofSeconds(5))
                        .withMaxRestartDeferral(Duration.ofMillis(300)), clock)) {
            asb.addSwap("s1", 100_000, "bitcoin lock transaction in mempool", false);
            slow.stopQuoting();
            assertEquals(1, asb.restarts);
        }
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void fixedPriceSellsAtTheLimitAndStopsWithoutRestart() throws Exception {
        try (eigenwallet.client.FixedPriceFeed feed = eigenwallet.client.FixedPriceFeed.start(bd("0.5"), 0)) {
            api.withFixedPrice(feed);
            asb.referencePrice = bd("0.0042");           // what the ASB reads from the feed
            Order order = api.sellXmrExact(bd("2"), bd("0.0042"), bd("0.001"), bd("0.0084"));

            assertNum("0.0042", feed.getPrice());
            assertFalse(feed.isPaused());
            assertNum("0.0084", order.getTargetBtc());   // exactly 2 x limit, no buffer
            assertNum("0", asb.loaded().askSpread());
            assertEquals(1, asb.restarts);

            api.cancel(order.getId());
            assertTrue(feed.isPaused());                 // no price: the ASB quotes nothing
            assertEquals(1, asb.restarts);

            // same swap sizes again: no restart at all
            Order again = api.sellXmrExact(bd("2"), bd("0.0042"), bd("0.001"), bd("0.0084"));
            assertEquals(OrderStatus.OPEN, again.getStatus());
            assertFalse(feed.isPaused());
            assertEquals(1, asb.restarts);

            clock.advance(Duration.ofHours(1));
            feed.pause("fee guard");
            api.sync();                                  // never reprices in fixed mode, keeps a pause
            assertEquals(1, asb.restarts);
            assertTrue(feed.isPaused());
        }
    }

    @Test
    void minimumSwapCanBeRaisedAndLowered() throws Exception {
        try (eigenwallet.client.FixedPriceFeed feed = eigenwallet.client.FixedPriceFeed.start(bd("0.5"), 0)) {
            api.withFixedPrice(feed);
            asb.referencePrice = bd("0.0042");
            Order order = api.sellXmrExact(bd("2"), bd("0.0042"), bd("0.001"), bd("0.0084"));
            assertEquals(1, asb.restarts);

            api.setMinSwap(order.getId(), bd("0.004"));
            assertNum("0.004", asb.loaded().minBuyBtc());
            assertEquals(2, asb.restarts);

            api.setMinSwap(order.getId(), bd("0.004"));       // unchanged: no restart
            assertEquals(2, asb.restarts);

            api.setMinSwap(order.getId(), bd("1"));           // above the largest swap: capped
            assertNum("0.0084", asb.loaded().minBuyBtc());
            assertEquals(3, asb.restarts);
        }
    }
}
