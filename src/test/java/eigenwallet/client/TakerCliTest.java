package eigenwallet.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TakerCliTest {

    @TempDir
    Path dir;

    @Test
    void dataDirLinkIntoALockedVaultSaysSo() throws Exception {
        Path vault = dir.resolve("vault");                    // not there: the vault is locked
        Path data = dir.resolve("taker-data");
        Files.createSymbolicLink(data, vault.resolve("taker-data"));
        TakerCli cli = new TakerCli(Path.of("/bin/true"), false, data, List.of(), null, false, Duration.ofSeconds(5));
        EigenwalletException e = assertThrows(EigenwalletException.class, cli::balance);
        assertTrue(e.getMessage().contains("Is the vault locked?"), e.getMessage());
    }

    @Test
    void danglingLinkHigherUpIsFoundToo() throws Exception {
        Path share = dir.resolve("share");
        Files.createSymbolicLink(share, dir.resolve("vault/xmr-btc-swap"));
        EigenwalletException e = assertThrows(EigenwalletException.class,
                () -> TakerCli.checkNotDanglingLink(share.resolve("cli")));
        assertTrue(e.getMessage().contains(share.toString()), e.getMessage());
    }

    @Test
    void normalDirectoryIsFine() throws Exception {
        Path data = Files.createDirectories(dir.resolve("data"));
        TakerCli.checkNotDanglingLink(data);
        TakerCli.checkNotDanglingLink(dir.resolve("not-yet-created")); // a missing plain dir is the CLI's own business
    }
}
