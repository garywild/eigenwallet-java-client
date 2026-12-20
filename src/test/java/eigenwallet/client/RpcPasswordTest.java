package eigenwallet.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.GraphicsEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RpcPasswordTest {

    @TempDir
    Path dir;

    private FakeAsb asb;

    @BeforeEach
    void setUp() throws Exception {
        asb = new FakeAsb(TestConfigs.write(dir));
    }

    @AfterEach
    void tearDown() {
        asb.close();
    }

    @Test
    void fileComesFirstAndLosesItsTrailingNewline() throws Exception {
        Path file = dir.resolve("rpc-password");
        Files.writeString(file, FakeAsb.PASSWORD + "\n");
        RpcPassword.Obtained pw = RpcPassword.obtain(
                Map.of(RpcPassword.ENV_FILE, file.toString(), RpcPassword.ENV, "other"), null);
        assertEquals(FakeAsb.PASSWORD, pw.password());
        assertEquals(RpcPassword.Source.FILE, pw.source());
        assertFalse(pw.toString().contains(FakeAsb.PASSWORD), "toString must not show the password");
    }

    @Test
    void environmentVariable() {
        RpcPassword.Obtained pw = RpcPassword.obtain(Map.of(RpcPassword.ENV, "s3cret"), null);
        assertEquals("s3cret", pw.password());
        assertEquals(RpcPassword.Source.ENVIRONMENT, pw.source());
    }

    @Test
    void connectChecksThePassword() {
        AsbRpcClient rpc = RpcPassword.connect(asb.uri(), Map.of(RpcPassword.ENV, FakeAsb.PASSWORD));
        rpc.checkConnection();
    }

    @Test
    void wrongPasswordFromTheEnvironmentFailsAtOnce() {
        EigenwalletException e = assertThrows(EigenwalletException.class,
                () -> RpcPassword.connect(asb.uri(), Map.of(RpcPassword.ENV, "wrong")));
        assertEquals(EigenwalletException.Reason.UNAUTHORIZED, e.getReason());
        assertTrue(e.getMessage().contains(RpcPassword.ENV), e.getMessage());
    }

    @Test
    void missingFileIsAClearError() {
        EigenwalletException e = assertThrows(EigenwalletException.class, () -> RpcPassword.obtain(
                Map.of(RpcPassword.ENV_FILE, dir.resolve("missing").toString()), null));
        assertTrue(e.getMessage().contains(RpcPassword.ENV_FILE), e.getMessage());
    }

    @Test
    void noSourceWithoutScreenOrTerminalFailsInsteadOfHanging() {
        if (!GraphicsEnvironment.isHeadless() || System.console() != null) {
            return; // only meaningful in a headless run without a terminal
        }
        EigenwalletException e = assertThrows(EigenwalletException.class, () -> RpcPassword.obtain(Map.of(), null));
        assertTrue(e.getMessage().contains(RpcPassword.ENV_FILE), e.getMessage());
    }
}
