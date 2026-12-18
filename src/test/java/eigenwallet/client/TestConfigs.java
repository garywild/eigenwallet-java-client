package eigenwallet.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A config.toml shaped like the one the ASB writes. */
public final class TestConfigs {

    public static final String SAMPLE = """
            [data]
            dir = "/home/user/.local/share/eigenwallet/asb/mainnet"

            [network]
            listen = ["/ip4/0.0.0.0/tcp/9939"]
            rendezvous_point = []

            [bitcoin]
            electrum_rpc_urls = ["tcp://127.0.0.1:50001"]
            target_block = 1
            network = "Mainnet"

            [monero]
            daemon_url = "http://127.0.0.1:18081/"
            network = "Mainnet"

            [tor]
            register_hidden_service = true
            hidden_service_num_intro_points = 5

            [maker]
            min_buy_btc = 0.002 # smallest swap
            max_buy_btc = 0.05
            ask_spread = 0.02
            price_ticker_source_kraken_enabled = true
            """;

    private TestConfigs() {
    }

    public static Path write(Path dir) throws IOException {
        Path p = dir.resolve("config.toml");
        Files.writeString(p, SAMPLE);
        return p;
    }
}
