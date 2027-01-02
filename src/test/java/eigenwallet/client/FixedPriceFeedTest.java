package eigenwallet.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.net.BindException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FixedPriceFeedTest {

    @TempDir
    Path dir;

    private static String get(String url) throws Exception {
        return HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()
                .send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    @Test
    void servesThePriceAsHtxTicker() throws Exception {
        try (FixedPriceFeed feed = FixedPriceFeed.start(new BigDecimal("0.00814"), 0)) {
            String xmr = get(feed.url() + "?symbol=xmrusdt");
            assertTrue(xmr.contains("\"status\":\"ok\"") && xmr.contains("\"ask\":[0.00814,1]"), xmr);
            String btc = get(feed.url() + "?symbol=btcusdt");
            assertTrue(btc.contains("\"ask\":[1,1]"), btc);
            assertEquals(2, feed.getRequests());
            assertTrue(get(feed.url()).contains("bad-request"));
            assertTrue(get("http://127.0.0.1:" + feed.port() + "/").contains("0.00814 BTC per XMR"));

            feed.setStatus("Order", java.util.List.<String[]>of(new String[]{"Per swap", "minimaal 4.9 XMR <b>"}));
            String page = get("http://127.0.0.1:" + feed.port() + "/");
            assertTrue(page.contains("minimaal 4.9 XMR &lt;b&gt;") && page.contains("<h2>Order</h2>"), page);

            feed.setPrice(new BigDecimal("0.0082"));
            assertTrue(get(feed.url() + "?symbol=xmrusdt").contains("[0.0082,1]"));
        }
    }

    @Test
    void pausedGivesNoPrice() throws Exception {
        try (FixedPriceFeed feed = FixedPriceFeed.start(new BigDecimal("0.00814"), 0)) {
            feed.pause("fee te hoog");
            assertTrue(feed.isPaused());
            String body = get(feed.url() + "?symbol=xmrusdt");
            assertTrue(body.contains("\"status\":\"error\"") && body.contains("fee te hoog"), body);
            feed.resume();
            assertFalse(feed.isPaused());
            assertTrue(get(feed.url() + "?symbol=xmrusdt").contains("\"status\":\"ok\""));
        }
        try (FixedPriceFeed feed = FixedPriceFeed.startPaused("geen order", 0)) {
            assertTrue(get(feed.url() + "?symbol=xmrusdt").contains("geen order"));
            assertThrows(IllegalStateException.class, feed::resume);
        }
    }

    @Test
    void onlyOneFeedPerPort() throws Exception {
        try (FixedPriceFeed feed = FixedPriceFeed.start(new BigDecimal("0.008"), 0)) {
            assertThrows(BindException.class, () -> FixedPriceFeed.start(new BigDecimal("0.008"), feed.port()));
        }
    }

    @Test
    void configurePointsTheAsbAtTheFeedOnce() throws Exception {
        Path toml = dir.resolve("config.toml");
        Files.writeString(toml, "[bitcoin]\ntarget_block = 1\n\n[maker]\nmin_buy_btc = 0.01\nmax_buy_btc = 0.02\nask_spread = 0.0\n"
                + "price_ticker_source_kraken_enabled = true # x\nprice_ticker_source_exolix_api_key = \"k\"\n\n[tor]\nx = 1\n");
        try (FixedPriceFeed feed = FixedPriceFeed.start(new BigDecimal("0.008"), 0)) {
            assertTrue(feed.configure(toml));
            String t = Files.readString(toml);
            assertTrue(t.contains("price_ticker_source_kraken_enabled = false"), t);
            assertTrue(t.contains("price_ticker_source_htx_enabled = true"), t);
            assertTrue(t.contains("price_ticker_rest_url_htx = \"" + feed.url() + "\""), t);
            assertTrue(t.contains("price_ticker_validity_duration_secs = 120"), t);
            assertTrue(t.contains("# price_ticker_source_exolix_api_key"), t);
            assertTrue(t.indexOf("price_ticker_validity") < t.indexOf("[tor]"), t);
            assertTrue(Files.exists(dir.resolve("config.toml.before-fixed-price")));
            assertFalse(feed.configure(toml));
            assertEquals(new BigDecimal("0.01"), new AsbConfigFile(toml).read().minBuyBtc());
        }
    }
}
