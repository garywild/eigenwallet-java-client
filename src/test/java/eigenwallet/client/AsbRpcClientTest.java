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
        EigenwalletException e = assertThrows(EigenwalletException.class, rpc::peerId);
        assertEquals(-32601, e.getRpcCode());
    }

    @Test
    void withdrawSendsAmount() {
        AsbRpcClient.WithdrawResult r = rpc.withdrawBtc("bc1qdest", 12_345L);
        assertEquals(12_345, r.amountSats());
        assertEquals("withdraw-txid", r.txid());
    }
}
