package eigenwallet.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsbConfigFileTest {

    @TempDir
    Path dir;

    @Test
    void readsMakerSettings() throws Exception {
        AsbConfigFile config = new AsbConfigFile(TestConfigs.write(dir));
        AsbConfigFile.MakerSettings s = config.read();
        assertEquals(0, new BigDecimal("0.002").compareTo(s.minBuyBtc()));
        assertEquals(0, new BigDecimal("0.05").compareTo(s.maxBuyBtc()));
        assertEquals(0, new BigDecimal("0.02").compareTo(s.askSpread()));
    }

    @Test
    void writesOnlyTheThreeValuesAndKeepsTheRest() throws Exception {
        Path path = TestConfigs.write(dir);
        AsbConfigFile config = new AsbConfigFile(path);
        assertTrue(config.write(new AsbConfigFile.MakerSettings(
                new BigDecimal("0.001"), new BigDecimal("0.0125"), new BigDecimal("0.0315"))));

        String text = Files.readString(path);
        assertTrue(text.contains("min_buy_btc = 0.001 # smallest swap"), text);
        assertTrue(text.contains("max_buy_btc = 0.0125"), text);
        assertTrue(text.contains("ask_spread = 0.0315"), text);
        assertTrue(text.contains("price_ticker_source_kraken_enabled = true"), text);
        assertTrue(text.contains("target_block = 1"), text);
        assertTrue(Files.exists(dir.resolve("config.toml.bak")));

        AsbConfigFile.MakerSettings s = config.read();
        assertEquals(0, new BigDecimal("0.0125").compareTo(s.maxBuyBtc()));
    }

    @Test
    void zeroIsWrittenAsTomlFloat() throws Exception {
        Path path = TestConfigs.write(dir);
        AsbConfigFile config = new AsbConfigFile(path);
        config.write(new AsbConfigFile.MakerSettings(BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.02")));
        String text = Files.readString(path);
        assertTrue(text.contains("min_buy_btc = 0.0 # smallest swap"), text);
        assertTrue(text.contains("max_buy_btc = 0.0"), text);
    }

    @Test
    void unchangedSettingsDoNotTouchTheFile() throws Exception {
        AsbConfigFile config = new AsbConfigFile(TestConfigs.write(dir));
        assertFalse(config.write(new AsbConfigFile.MakerSettings(
                new BigDecimal("0.0020"), new BigDecimal("0.05"), new BigDecimal("0.020"))));
        assertFalse(Files.exists(dir.resolve("config.toml.bak")));
    }

    @Test
    void doesNotTouchSameKeyInOtherSections() throws Exception {
        Path path = dir.resolve("config.toml");
        Files.writeString(path, "[other]\nask_spread = 0.9\n\n[maker]\nmin_buy_btc = 0.1\nmax_buy_btc = 0.2\n"
                + "ask_spread = 0.01\n");
        AsbConfigFile config = new AsbConfigFile(path);
        config.write(new AsbConfigFile.MakerSettings(new BigDecimal("0.1"), new BigDecimal("0.2"),
                new BigDecimal("0.05")));
        String text = Files.readString(path);
        assertTrue(text.startsWith("[other]\nask_spread = 0.9\n"), text);
        assertTrue(text.contains("[maker]\nmin_buy_btc = 0.1\nmax_buy_btc = 0.2\nask_spread = 0.05"), text);
    }

    @Test
    void rejectsSpreadOutsideZeroToOne() throws Exception {
        AsbConfigFile config = new AsbConfigFile(TestConfigs.write(dir));
        assertThrows(IllegalArgumentException.class, () -> config.write(new AsbConfigFile.MakerSettings(
                BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("-0.01"))));
    }
}
