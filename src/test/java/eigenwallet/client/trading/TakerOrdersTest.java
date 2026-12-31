package eigenwallet.client.trading;

import eigenwallet.client.BuyXmrProcess;
import eigenwallet.client.TakerCli;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Buy orders against a fake {@code swap} script that prints the patched CLI's JSON log lines. */
class TakerOrdersTest {

    private static final String SWAP_ID = "6f1c2c4e-1d55-4b0e-9a0e-1f6a1b8c3d21";
    private static final String XMR_ADDRESS = "5ExampleStagenetAddress";

    /**
     * Fake CLI. `buy-xmr` logs start + deposit address, waits for the file `go` (up to 20 s), then logs
     * "Swap starting", waits for `finish`, then logs "Swap completed" with the state in the file `state`.
     */
    private static final String SCRIPT = """
            #!/bin/bash
            DIR="$(cd "$(dirname "$0")" && pwd)"
            echo "$@" > "$DIR/args.txt"
            if [[ " $* " == *" history "* ]]; then
              echo '{"level":"INFO","fields":{"message":"Opening database"}}'
              echo '{"swaps":[{"swap_id":"%1$s","state":"xmr is redeemed"}]}'
              exit 0
            fi
            if [[ " $* " == *" list-sellers "* ]]; then
              echo '{"level":"INFO","fields":{"message":"Discovering makers"}}'
              echo '{"sellers":[]}'
              echo '{"sellers":[{"peer_id":"12D3KooWexpensive","multiaddr":"/onion3/aaa:9939","version":"5.2.0","price_sat":410000,"min_quantity_sat":100000,"max_quantity_sat":5000000,"has_reserve_proof":true},{"peer_id":"12D3KooWcheap","multiaddr":"/ip4/1.2.3.4/tcp/9939","version":null,"price_sat":400000,"min_quantity_sat":50000,"max_quantity_sat":0,"has_reserve_proof":false}]}'
              exit 0
            fi
            if [[ " $* " == *" buy-xmr "* ]]; then
              echo '{"level":"INFO","fields":{"message":"Starting buy-xmr","swap_id":"%1$s","max_price":"0.0042 BTC"}}'
              echo 'plain text line that is not JSON'
              echo '{"level":"INFO","fields":{"message":"Waiting for Bitcoin. Send BTC to the deposit address to start the swap","deposit_address":"tb1qdeposit","swap_id":"%1$s"}}'
              for i in $(seq 1 200); do [ -f "$DIR/go" ] && break; sleep 0.1; done
              [ -f "$DIR/go" ] || exit 3
              echo '{"level":"INFO","fields":{"message":"Selected maker","peer_id":"12D3KooWmaker","price":"0.004 BTC"}}'
              echo '{"level":"INFO","fields":{"message":"Swap starting","swap_id":"%1$s","seller_peer_id":"12D3KooWmaker","btc_lock_amount_sat":400000,"price_sat":400000}}'
              for i in $(seq 1 200); do [ -f "$DIR/finish" ] && break; sleep 0.1; done
              STATE="$(cat "$DIR/state" 2>/dev/null || echo 'xmr is redeemed')"
              echo "{\\"level\\":\\"INFO\\",\\"fields\\":{\\"message\\":\\"Swap completed\\",\\"swap_id\\":\\"%1$s\\",\\"state\\":\\"$STATE\\"}}"
              exit 0
            fi
            exit 0
            """.formatted(SWAP_ID);

    @TempDir
    Path dir;

    private Path script;
    private EigenwalletTradingApi api;

    @BeforeEach
    void setUp() throws Exception {
        script = dir.resolve("swap");
        Files.writeString(script, SCRIPT);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        TakerCli taker = new TakerCli(script, true, dir.resolve("data"), List.of("tcp://127.0.0.1:50001"));
        api = EigenwalletTradingApi.takerOnly(taker, XMR_ADDRESS, new OrderStore(dir.resolve("orders.json")));
    }

    @AfterEach
    void tearDown() throws Exception {
        // Let every fake swap process run to the end and wait until its last output has been handled
        // (that updates orders.json in the temp dir), so JUnit can delete the temp dir afterwards.
        Files.writeString(dir.resolve("go"), "");
        Files.writeString(dir.resolve("finish"), "");
        for (Order o : api.getOrders()) {
            BuyXmrProcess process = api.getTakerProcess(o.getId()).orElse(null);
            if (process != null) {
                assertTrue(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS), "fake swap did not exit");
            }
        }
        api.close();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not met in time");
            }
            Thread.sleep(50);
        }
    }

    private Order order(UUID id) {
        return api.getOrder(id).orElseThrow();
    }

    @Test
    void buyXmrRunsUntilFilled() throws Exception {
        Order placed = api.buyXmr(new BigDecimal("1"), new BigDecimal("0.0042"));
        UUID id = placed.getId();
        assertEquals(OrderSide.BUY_XMR, placed.getSide());

        await(() -> "tb1qdeposit".equals(order(id).getDepositAddress()));
        assertEquals(OrderStatus.OPEN, order(id).getStatus());
        assertEquals(SWAP_ID, order(id).getTakerSwapId());
        String args = Files.readString(dir.resolve("args.txt"));
        assertTrue(args.contains("--testnet"), args);
        assertTrue(args.contains("buy-xmr --receive-address " + XMR_ADDRESS + " --max-price 0.0042 --max-btc 0.0042"),
                args);
        assertTrue(args.contains("--electrum-rpc tcp://127.0.0.1:50001"), args);

        Files.writeString(dir.resolve("go"), "");
        await(() -> order(id).getStatus() == OrderStatus.COMPLETING);
        assertEquals(400_000, order(id).getPendingBtcSats());
        assertThrows(IllegalStateException.class, () -> api.cancel(id));

        Files.writeString(dir.resolve("finish"), "");
        await(() -> order(id).getStatus() == OrderStatus.FILLED);
        Order filled = order(id);
        assertEquals(400_000, filled.getFilledBtcSats());
        assertEquals(1_000_000_000_000L, filled.getFilledXmrPico()); // 0.004 BTC at 0.004 BTC/XMR = 1 XMR
        assertEquals(0, filled.getPendingBtcSats());
        assertTrue(api.getOpenOrders().isEmpty());
    }

    @Test
    void sellBtcUsesBtcAmount() throws Exception {
        Order placed = api.sellBtc(new BigDecimal("0.01"), new BigDecimal("0.0045"));
        await(() -> order(placed.getId()).getDepositAddress() != null);
        String args = Files.readString(dir.resolve("args.txt"));
        assertTrue(args.contains("--max-price 0.0045 --max-btc 0.01"), args);
        api.cancel(placed.getId());
    }

    @Test
    void cancelWhileWaitingStopsTheProcess() throws Exception {
        Order placed = api.buyXmr(new BigDecimal("1"), new BigDecimal("0.0042"));
        UUID id = placed.getId();
        await(() -> order(id).getDepositAddress() != null);

        Order cancelled = api.cancel(id);
        assertEquals(OrderStatus.CANCELLED, cancelled.getStatus());
        BuyXmrProcess process = api.getTakerProcess(id).orElseThrow();
        await(() -> !process.isAlive());
        Thread.sleep(200);
        assertEquals(OrderStatus.CANCELLED, order(id).getStatus());
        assertTrue(api.getOpenOrders().isEmpty());
    }

    @Test
    void failedSwapEndsAsFailed() throws Exception {
        Files.writeString(dir.resolve("state"), "btc is refunded");
        Order placed = api.buyXmr(new BigDecimal("1"), new BigDecimal("0.0042"));
        Files.writeString(dir.resolve("go"), "");
        Files.writeString(dir.resolve("finish"), "");
        await(() -> order(placed.getId()).getStatus() == OrderStatus.FAILED);
        assertEquals(0, order(placed.getId()).getFilledBtcSats());
        assertTrue(order(placed.getId()).getMessage().contains("btc is refunded"));
    }

    @Test
    void oneBuyAtATime() throws Exception {
        api.buyXmr(new BigDecimal("1"), new BigDecimal("0.0042"));
        assertThrows(IllegalStateException.class, () -> api.buyXmr(new BigDecimal("1"), new BigDecimal("0.0042")));
    }

    @Test
    void sellingXmrNeedsAnAsb() {
        assertThrows(IllegalStateException.class, () -> api.sellXmr(new BigDecimal("1"), new BigDecimal("0.004")));
    }

    @Test
    void buyWithoutTakerIsRefused() {
        try (EigenwalletTradingApi makerOnly = new EigenwalletTradingApi(null, null, null,
                new OrderStore(dir.resolve("other.json")))) {
            assertThrows(IllegalStateException.class,
                    () -> makerOnly.buyXmr(new BigDecimal("1"), new BigDecimal("0.004")));
        }
    }

    @Test
    void orderWithoutRunningProcessIsReadFromHistory() throws Exception {
        // As if your program restarted while the swap was running: no process, state in the CLI's history.
        OrderStore store = new OrderStore(dir.resolve("restarted.json"));
        Order order = new Order(UUID.randomUUID(), OrderSide.BUY_XMR, 400_000, 400_000, 0, 0,
                java.time.Instant.now());
        order.setStatus(OrderStatus.COMPLETING);
        order.setTakerSwapId(SWAP_ID);
        order.setPendingBtcSats(400_000);
        store.save(order);
        try (EigenwalletTradingApi restarted = EigenwalletTradingApi.takerOnly(
                new TakerCli(script, true, dir.resolve("data"), List.of()), XMR_ADDRESS, store)) {
            restarted.sync();

            Order synced = restarted.getOrder(order.getId()).orElseThrow();
            assertEquals(OrderStatus.FILLED, synced.getStatus());
            assertEquals(400_000, synced.getFilledBtcSats());
            assertFalse(synced.isOpen());
        }
    }

    @Test
    void listSellersReturnsTheLastQuotesCheapestFirst() throws Exception {
        TakerCli taker = new TakerCli(script, false, dir.resolve("data"), List.of());
        List<TakerCli.MakerQuote> makers = taker.listSellers(java.time.Duration.ofSeconds(30),
                List.of("/dns4/rendezvous.example/tcp/8888/p2p/12D3KooWrv"));

        assertEquals(2, makers.size());
        TakerCli.MakerQuote cheapest = makers.get(0);
        assertEquals("12D3KooWcheap", cheapest.peerId());
        assertEquals(0, new BigDecimal("0.004").compareTo(cheapest.price()));
        assertFalse(cheapest.isAvailable());
        assertEquals(null, cheapest.version());
        TakerCli.MakerQuote second = makers.get(1);
        assertEquals("12D3KooWexpensive", second.peerId());
        assertTrue(second.isAvailable());
        assertTrue(second.hasReserveProof());
        assertEquals("5.2.0", second.version());
        assertEquals(0, new BigDecimal("0.05").compareTo(second.maxQuantityBtc()));

        String args = Files.readString(dir.resolve("args.txt"));
        assertTrue(args.contains("list-sellers --duration-seconds 30 --rendezvous-point "
                + "/dns4/rendezvous.example/tcp/8888/p2p/12D3KooWrv"), args);
    }

    @Test
    void lockedVaultBlocksBuyingAndListing() throws Exception {
        Path mounts = dir.resolve("mounts");
        Files.writeString(mounts, "/dev/sda1 / ext4 rw 0 0\n"); // vault not mounted
        Path vaultDir = Files.createDirectories(dir.resolve("vault"));
        eigenwallet.client.VaultGuard guard = eigenwallet.client.VaultGuardAccess.guard(vaultDir, mounts);
        api.requireVault(guard, dir.resolve("data"));

        assertThrows(eigenwallet.client.EigenwalletException.class,
                () -> api.buyXmr(new BigDecimal("1"), new BigDecimal("0.0042")));
        assertTrue(api.getOrders().isEmpty(), "no order may be stored while the vault is locked");
        assertFalse(Files.exists(dir.resolve("args.txt")), "the CLI must not have been started");
    }

    @Test
    void xmrAmountFromBtcAndPrice() {
        assertEquals(2_500_000_000_000L, EigenwalletTradingApi.xmrFor(1_000_000, 400_000));
        assertEquals(0, EigenwalletTradingApi.xmrFor(1_000_000, 0));
    }
}
