package eigenwallet.client;

import java.nio.file.Path;
import java.util.Set;

/** Lets tests in other packages build a VaultGuard with a fake mounts file. */
public final class VaultGuardAccess {

    private VaultGuardAccess() {
    }

    public static VaultGuard guard(Path vault, Path mountsFile) {
        return new VaultGuard(vault, mountsFile, Set.of("fuse.gocryptfs"));
    }
}
