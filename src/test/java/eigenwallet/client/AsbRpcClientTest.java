package eigenwallet.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsbRpcClientTest {

    @TempDir
    Path dir;

    private FakeAsb asb;
    private AsbRpcClient rpc;

    @BeforeEach
    void setUp() throws Exception {
        asb = new FakeAsb(TestConfigs.write(dir));
        rpc = new AsbRpcClient(asb.uri(), FakeAsb.PASSWORD);
    }

    @AfterEach
    void tearDown() {
        asb.close();
    }

    @Test
    void sendsBearerPassword() {
        rpc.checkConnection();
        assertEquals("Bearer " + FakeAsb.PASSWORD, asb.lastAuthHeader);
    }

    @Test
    void wrongPasswordIsReported() {
        AsbRpcClient wrong = new AsbRpcClient(asb.uri(), "nope");
        EigenwalletException e = assertThrows(EigenwalletException.class, wrong::checkConnection);
        assertTrue(e.getMessage().contains("401"), e.getMessage());
        assertFalse(wrong.isReachable());
    }

    @Test
    void unreachableAsbSaysSo() {
        AsbRpcClient none = new AsbRpcClient(java.net.URI.create("http://127.0.0.1:9"), FakeAsb.PASSWORD);
        EigenwalletException e = assertThrows(EigenwalletException.class, none::checkConnection);
        assertEquals(EigenwalletException.Reason.UNREACHABLE, e.getReason());
        assertTrue(e.isTemporary());
        assertTrue(e.getMessage().contains("not reachable") && !e.getMessage().contains("null"), e.getMessage());
    }

    @Test
    void slowAsbIsNotReady() throws Exception {
        try (java.net.ServerSocket silent = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            AsbRpcClient slow = new AsbRpcClient(java.net.URI.create("http://127.0.0.1:" + silent.getLocalPort()),
                    FakeAsb.PASSWORD, java.time.Duration.ofMillis(300));
            EigenwalletException e = assertThrows(EigenwalletException.class, slow::getCurrentQuote);
            assertEquals(EigenwalletException.Reason.NOT_READY, e.getReason());
            assertTrue(e.getMessage().contains("busy"), e.getMessage());
        }
    }

    @Test
    void walletStillSyncingIsNotReady() {
        asb.quoteError = "Failed to compute quote: Failed to get unlocked Monero balance";
        asb.quoteErrorsLeft = 1;
        EigenwalletException e = assertThrows(EigenwalletException.class, rpc::getCurrentQuote);
        assertEquals(EigenwalletException.Reason.NOT_READY, e.getReason());
        assertTrue(e.isTemporary());
    }

    @Test
    void wrongPasswordHasItsOwnReason() {
        AsbRpcClient wrong = new AsbRpcClient(asb.uri(), "nope");
        EigenwalletException e = assertThrows(EigenwalletException.class, wrong::checkConnection);
        assertEquals(EigenwalletException.Reason.UNAUTHORIZED, e.getReason());
        assertFalse(e.isTemporary());
    }

    @Test
    void balancesInWholeCoins() {
        asb.xmrBalancePico = 306_536_065_949L;
        assertEquals(0, new BigDecimal("0.306536065949").compareTo(rpc.moneroBalanceXmr()));
        assertEquals(0, new BigDecimal("0.00151375").compareTo(rpc.bitcoinBalanceBtc()));
        assertEquals(1, asb.refreshes); // the Bitcoin wallet is synced first
    }

    @Test
    void parsesQuote() {
        AsbRpcClient.Quote q = rpc.getCurrentQuote();
        // 0.0040 * 1.02 = 0.00408 BTC
        assertEquals(408_000, q.priceSats());
        assertEquals(0, new BigDecimal("0.00408").compareTo(q.price()));
        assertEquals(200_000, q.minQuantitySats());
        assertEquals(5_000_000, q.maxQuantitySats());
    }

    @Test
    void parsesSwaps() {
        asb.addSwap("a", 1_000_000, "btc is redeemed", true);
        List<AsbRpcClient.Swap> swaps = rpc.getSwaps();
        assertEquals(1, swaps.size());
        assertEquals("a", swaps.get(0).swapId());
        assertEquals(1_000_000, swaps.get(0).btcAmountSats());
        assertTrue(swaps.get(0).completed());
    }

    @Test
    void rpcErrorsBecomeExceptions() {
        EigenwalletException e = assertThrows(EigenwalletException.class, rpc::wormholeServices);
        assertEquals(-32601, e.getRpcCode());
        assertEquals(EigenwalletException.Reason.RPC_ERROR, e.getReason());
    }

    @Test
    void withdrawSendsAmount() {
        AsbRpcClient.WithdrawResult r = rpc.withdrawBtc("bc1qdest", 12_345L);
        assertEquals(12_345, r.amountSats());
        assertEquals("withdraw-txid", r.txid());
    }
}
