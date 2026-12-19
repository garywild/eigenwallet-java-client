package eigenwallet.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Refuses to go on unless the key directories (seed.pem and wallets of the ASB and the swap CLI) are inside an
 * unlocked encrypted vault (gocryptfs, see {@code deploy/} in this repository).
 *
 * <p>Without this check, a locked vault or a key directory outside it could make the ASB or the CLI create a
 * new, unencrypted seed on disk. Linux only: it reads {@code /proc/self/mounts}.
 *
 * <pre>
 * VaultGuard vault = VaultGuard.gocryptfs(Path.of(home, "eigenwallet-vault"));
 * vault.check(Path.of(home, ".local/share/xmr-btc-swap"), Path.of(home, "eigenwallet-mainnet/taker-data"));
 * </pre>
 */
public final class VaultGuard {

    private final Path vault;
    private final Path mountsFile;
    private final Set<String> fsTypes;

    VaultGuard(Path vault, Path mountsFile, Set<String> fsTypes) {
        this.vault = Objects.requireNonNull(vault).toAbsolutePath().normalize();
        this.mountsFile = Objects.requireNonNull(mountsFile);
        this.fsTypes = Set.copyOf(fsTypes);
    }

    /** A guard for a gocryptfs vault mounted at {@code vault}. */
    public static VaultGuard gocryptfs(Path vault) {
        return new VaultGuard(vault, Path.of("/proc/self/mounts"), Set.of("fuse.gocryptfs"));
    }

    public Path getVault() {
        return vault;
    }

    /** {@code true} when the vault is mounted (unlocked). */
    public boolean isUnlocked() {
        List<String> lines;
        try {
            lines = Files.readAllLines(mountsFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new EigenwalletException("Cannot read " + mountsFile + " to check the vault (Linux only)", e);
        }
        for (String line : lines) {
            String[] fields = line.split(" ");
            if (fields.length < 3) {
                continue;
            }
            Path mountPoint = Path.of(unescape(fields[1])).normalize();
            if (mountPoint.equals(vault) && fsTypes.contains(fields[2])) {
                return true;
            }
        }
        return false;
    }

    /**
     * Throws unless the vault is unlocked and every given directory resolves (following symlinks) to a place
     * inside it.
     */
    public void check(Path... keyDirs) {
        if (!isUnlocked()) {
            throw new EigenwalletException("The vault " + vault + " is locked (or not a gocryptfs mount). "
                    + "Unlock it first: eigenwallet-unlock");
        }
        Path vaultReal;
        try {
            vaultReal = vault.toRealPath();
        } catch (IOException e) {
            throw new EigenwalletException("Cannot resolve the vault " + vault, e);
        }
        for (Path dir : keyDirs) {
            Path real;
            try {
                real = dir.toRealPath();
            } catch (IOException e) {
                throw new EigenwalletException("Key directory " + dir + " does not exist (or points into a locked "
                        + "vault). Run deploy/vault-init.sh to set it up inside the vault.", e);
            }
            if (!real.startsWith(vaultReal)) {
                throw new EigenwalletException("Key directory " + dir + " is not inside the vault " + vault
                        + " (it resolves to " + real + "). Run deploy/vault-init.sh to move it into the vault.");
            }
        }
    }

    /** /proc/mounts escapes space, tab, newline and backslash as octal (\040 etc.). */
    static String unescape(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && isOctal(s, i + 1) && isOctal(s, i + 2) && isOctal(s, i + 3)) {
                out.append((char) Integer.parseInt(s.substring(i + 1, i + 4), 8));
                i += 3;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isOctal(String s, int i) {
        return i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '7';
    }
}
