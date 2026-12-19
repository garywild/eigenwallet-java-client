package eigenwallet.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VaultGuardTest {

    @TempDir
    Path dir;

    private Path vault;
    private Path mounts;
    private VaultGuard guard;

    @BeforeEach
    void setUp() throws Exception {
        vault = Files.createDirectories(dir.resolve("my vault"));
        mounts = dir.resolve("mounts");
        guard = new VaultGuard(vault, mounts, Set.of("fuse.gocryptfs"));
    }

    private void mounted(boolean yes) throws Exception {
        String escaped = vault.toAbsolutePath().toString().replace(" ", "\\040");
        String line = yes ? "gocryptfs " + escaped + " fuse.gocryptfs rw,nosuid,nodev 0 0\n" : "";
        Files.writeString(mounts, "/dev/sda1 / ext4 rw 0 0\n" + line);
    }

    @Test
    void keyDirInsideUnlockedVaultPasses() throws Exception {
        mounted(true);
        Path inVault = Files.createDirectories(vault.resolve("xmr-btc-swap"));
        Path link = Files.createSymbolicLink(dir.resolve("xmr-btc-swap-link"), inVault);
        assertTrue(guard.isUnlocked());
        guard.check(link, inVault);
    }

    @Test
    void lockedVaultIsRefused() throws Exception {
        mounted(false);
        assertFalse(guard.isUnlocked());
        EigenwalletException e = assertThrows(EigenwalletException.class, () -> guard.check());
        assertTrue(e.getMessage().contains("locked"), e.getMessage());
    }

    @Test
    void otherFilesystemTypeDoesNotCount() throws Exception {
        String escaped = vault.toAbsolutePath().toString().replace(" ", "\\040");
        Files.writeString(mounts, "tmpfs " + escaped + " tmpfs rw 0 0\n");
        assertFalse(guard.isUnlocked());
    }

    @Test
    void keyDirOutsideVaultIsRefused() throws Exception {
        mounted(true);
        Path outside = Files.createDirectories(dir.resolve("plain-keys"));
        EigenwalletException e = assertThrows(EigenwalletException.class, () -> guard.check(outside));
        assertTrue(e.getMessage().contains("not inside the vault"), e.getMessage());
    }

    @Test
    void danglingSymlinkIsRefused() throws Exception {
        mounted(true);
        Path link = Files.createSymbolicLink(dir.resolve("taker-data"), vault.resolve("taker-data")); // missing
        EigenwalletException e = assertThrows(EigenwalletException.class, () -> guard.check(link));
        assertTrue(e.getMessage().contains("does not exist"), e.getMessage());
    }

    @Test
    void unescapesProcMounts() {
        assertEquals("/home/a b/c\\d", VaultGuard.unescape("/home/a\\040b/c\\134d"));
        assertEquals("/plain", VaultGuard.unescape("/plain"));
        assertEquals("/trailing\\", VaultGuard.unescape("/trailing\\"));
    }

    @Test
    void takerCliChecksBeforeRunningAnything() throws Exception {
        mounted(false);
        Path script = dir.resolve("swap");
        Files.writeString(script, "#!/bin/bash\ntouch \"$(dirname \"$0\")/ran\"\n");
        script.toFile().setExecutable(true);
        TakerCli taker = new TakerCli(script, false, dir.resolve("taker-data"), List.of()).withVault(guard);

        assertThrows(EigenwalletException.class, taker::history);
        assertFalse(Files.exists(dir.resolve("ran")), "the CLI must not run while the vault is locked");

        mounted(true);
        Path data = Files.createDirectories(vault.resolve("taker-data"));
        TakerCli inVault = new TakerCli(script, false, data, List.of()).withVault(guard);
        inVault.history();
        assertTrue(Files.exists(dir.resolve("ran")));
    }
}
