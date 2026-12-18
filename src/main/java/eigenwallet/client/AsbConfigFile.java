package eigenwallet.client;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads and edits the three quote settings in the {@code [maker]} section of an ASB {@code config.toml}:
 * {@code min_buy_btc}, {@code max_buy_btc} and {@code ask_spread}.
 *
 * <p>The ASB has no RPC call to change its quote, so this is the only way. The file is edited line by line,
 * so comments and all other settings stay untouched; a backup is kept as {@code config.toml.bak}. The ASB only reads the
 * file on start, so restart it after a change (see {@link AsbRestarter}).
 */
public class AsbConfigFile {

    public static final String MIN_BUY_BTC = "min_buy_btc";
    public static final String MAX_BUY_BTC = "max_buy_btc";
    public static final String ASK_SPREAD = "ask_spread";

    private static final Pattern SECTION = Pattern.compile("^\\s*\\[\\s*([^\\]]+?)\\s*\\]\\s*(#.*)?$");

    private final Path path;

    public AsbConfigFile(Path path) {
        this.path = path;
    }

    public Path getPath() {
        return path;
    }

    /** The maker quote settings. Amounts in BTC, spread as a fraction (0.02 = 2%). */
    public record MakerSettings(BigDecimal minBuyBtc, BigDecimal maxBuyBtc, BigDecimal askSpread) {
    }

    public MakerSettings read() {
        List<String> lines = readLines();
        return new MakerSettings(
                new BigDecimal(requireValue(lines, MIN_BUY_BTC)),
                new BigDecimal(requireValue(lines, MAX_BUY_BTC)),
                new BigDecimal(requireValue(lines, ASK_SPREAD)));
    }

    /** Writes all three settings. Returns {@code true} when the file actually changed. */
    public synchronized boolean write(MakerSettings settings) {
        if (settings.minBuyBtc().signum() < 0 || settings.maxBuyBtc().signum() < 0) {
            throw new IllegalArgumentException("min/max_buy_btc must not be negative");
        }
        if (settings.askSpread().signum() < 0 || settings.askSpread().compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("ask_spread must be between 0 and 1, got " + settings.askSpread());
        }
        List<String> lines = readLines();
        List<String> original = new ArrayList<>(lines);
        setValue(lines, MIN_BUY_BTC, format(settings.minBuyBtc().setScale(8, java.math.RoundingMode.DOWN)));
        setValue(lines, MAX_BUY_BTC, format(settings.maxBuyBtc().setScale(8, java.math.RoundingMode.DOWN)));
        setValue(lines, ASK_SPREAD, format(settings.askSpread()));
        if (lines.equals(original)) {
            return false;
        }
        writeLines(lines);
        return true;
    }

    // ---------------------------------------------------------------- line editing

    private static String format(BigDecimal value) {
        String s = value.stripTrailingZeros().toPlainString();
        // TOML floats need a decimal point; the ASB parses these as floats.
        return s.contains(".") ? s : s + ".0";
    }

    private static Pattern keyPattern(String key) {
        return Pattern.compile("^(\\s*" + Pattern.quote(key) + "\\s*=\\s*)([^#]*?)(\\s*(#.*)?)$");
    }

    /** Index range [start, end) of the [maker] section's lines, or null. */
    private static int[] makerSection(List<String> lines) {
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = SECTION.matcher(lines.get(i));
            if (m.matches()) {
                if (start >= 0) {
                    return new int[] {start, i};
                }
                if (m.group(1).equals("maker")) {
                    start = i + 1;
                }
            }
        }
        return start >= 0 ? new int[] {start, lines.size()} : null;
    }

    private String requireValue(List<String> lines, String key) {
        int[] section = makerSection(lines);
        if (section == null) {
            throw new EigenwalletException("No [maker] section in " + path);
        }
        Pattern pattern = keyPattern(key);
        for (int i = section[0]; i < section[1]; i++) {
            Matcher m = pattern.matcher(lines.get(i));
            if (m.matches()) {
                return m.group(2).trim().replace("\"", "");
            }
        }
        throw new EigenwalletException("No " + key + " in [maker] section of " + path);
    }

    private void setValue(List<String> lines, String key, String value) {
        int[] section = makerSection(lines);
        if (section == null) {
            throw new EigenwalletException("No [maker] section in " + path);
        }
        Pattern pattern = keyPattern(key);
        for (int i = section[0]; i < section[1]; i++) {
            Matcher m = pattern.matcher(lines.get(i));
            if (m.matches()) {
                String old = m.group(2).trim();
                // Keep the line as it is when the value is numerically unchanged.
                if (!old.isEmpty() && isSameNumber(old, value)) {
                    return;
                }
                lines.set(i, m.group(1) + value + m.group(3));
                return;
            }
        }
        // Key missing: insert it right after the section header.
        lines.add(section[0], key + " = " + value);
    }

    private static boolean isSameNumber(String a, String b) {
        try {
            return new BigDecimal(a.replace("\"", "")).compareTo(new BigDecimal(b)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private List<String> readLines() {
        try {
            return new ArrayList<>(Files.readAllLines(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new EigenwalletException("Cannot read ASB config " + path, e);
        }
    }

    private void writeLines(List<String> lines) {
        try {
            Path backup = path.resolveSibling(path.getFileName() + ".bak");
            Files.copy(path, backup, StandardCopyOption.REPLACE_EXISTING);
            // Written in place rather than via rename: the eigenwallet orchestrator bind-mounts config.toml as a
            // single file into the asb container, and such a mount keeps pointing at the old file after a rename.
            Files.write(path, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new EigenwalletException("Cannot write ASB config " + path, e);
        }
    }
}
