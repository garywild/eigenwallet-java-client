package eigenwallet.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AsbWatchdogTest {

    @TempDir
    Path dir;

    private FakeAsb asb;
    private AsbRpcClient rpc;
    private MutableClock clock;
    private AsbWatchdog watchdog;

    @BeforeEach
    void setUp() throws Exception {
        asb = new FakeAsb(TestConfigs.write(dir));
        rpc = new AsbRpcClient(asb.uri(), FakeAsb.PASSWORD, Duration.ofMillis(200));
        clock = new MutableClock(Instant.parse("2027-01-01T00:00:00Z"));
        watchdog = new AsbWatchdog(rpc, asb::restart, Duration.ofMinutes(2), 3, Duration.ofMinutes(15), clock);
    }

    @AfterEach
    void tearDown() {
        watchdog.close();
        asb.close();
    }

    @Test
    void healthyAsbIsLeftAlone() {
        assertEquals(AsbWatchdog.Result.OK, watchdog.check());
        assertEquals(0, asb.restarts);
    }

    @Test
    void hangingAsbIsRestartedAfterThreeTimeouts() {
        asb.quoteDelayMillis = 1_000;
        assertEquals(AsbWatchdog.Result.HANGING, watchdog.check());
        assertEquals(AsbWatchdog.Result.HANGING, watchdog.check());
        assertEquals(AsbWatchdog.Result.RESTARTED, watchdog.check());
        assertEquals(1, asb.restarts);
    }

    @Test
    void oneGoodAnswerResetsTheCount() {
        asb.quoteDelayMillis = 1_000;
        watchdog.check();
        watchdog.check();
        asb.quoteDelayMillis = 0;
        assertEquals(AsbWatchdog.Result.OK, watchdog.check());
        asb.quoteDelayMillis = 1_000;
        assertEquals(AsbWatchdog.Result.HANGING, watchdog.check());
        assertEquals(0, asb.restarts);
    }

    @Test
    void notRestartedWhileASwapRuns() {
        asb.addSwap("s1", 100_000, "xmr lock transfer proof sent", false);
        asb.quoteDelayMillis = 1_000;
        watchdog.check();
        watchdog.check();
        assertEquals(AsbWatchdog.Result.NOT_RESTARTED_SWAP_RUNNING, watchdog.check());
        assertEquals(0, asb.restarts);
    }

    @Test
    void notRestartedTwiceWithinFifteenMinutes() {
        asb.quoteDelayMillis = 1_000;
        for (int i = 0; i < 3; i++) {
            watchdog.check();
        }
        assertEquals(1, asb.restarts);
        clock.advance(Duration.ofMinutes(6));
        for (int i = 0; i < 2; i++) {
            watchdog.check();
        }
        assertEquals(AsbWatchdog.Result.NOT_RESTARTED_TOO_SOON, watchdog.check());
        clock.advance(Duration.ofMinutes(10));
        assertEquals(AsbWatchdog.Result.RESTARTED, watchdog.check());
        assertEquals(2, asb.restarts);
    }

    @Test
    void walletStillSyncingIsNotAReasonToRestart() {
        asb.quoteError = "Failed to compute quote: Wallet is not synchronized";
        asb.quoteErrorsLeft = 10;
        for (int i = 0; i < 5; i++) {
            assertEquals(AsbWatchdog.Result.NOT_READY, watchdog.check());
        }
        assertEquals(0, asb.restarts);
    }

    @Test
    void stoppedAsbIsNotRestarted() {
        AsbWatchdog none = new AsbWatchdog(new AsbRpcClient(URI.create("http://127.0.0.1:9"), FakeAsb.PASSWORD),
                asb::restart, Duration.ofMinutes(2), 1, Duration.ofMinutes(15), clock);
        assertEquals(AsbWatchdog.Result.NOT_RUNNING, none.check());
        assertEquals(0, asb.restarts);
    }

    @Test
    void wrongPasswordIsNotRestarted() {
        AsbWatchdog wrong = new AsbWatchdog(new AsbRpcClient(asb.uri(), "nope"), asb::restart,
                Duration.ofMinutes(2), 1, Duration.ofMinutes(15), clock);
        assertEquals(AsbWatchdog.Result.ERROR, wrong.check());
        assertEquals(0, asb.restarts);
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
