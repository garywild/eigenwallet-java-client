package eigenwallet.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsbHealthTest {

    @TempDir
    Path dir;

    private FakeAsb asb;
    private AsbRpcClient rpc;

    @BeforeEach
    void setUp() throws Exception {
        asb = new FakeAsb(TestConfigs.write(dir));
        rpc = new AsbRpcClient(asb.uri(), FakeAsb.PASSWORD);
    }

    @AfterEach
    void tearDown() {
        asb.close();
    }

    @Test
    void healthyAsb() {
        AsbHealth h = AsbHealth.check(rpc);
        assertTrue(h.reachable());
        assertTrue(h.isHealthy(), h.report());
        assertEquals(2, h.rendezvousPoints()); // listed three times, two distinct
        assertEquals(2, h.registeredRendezvousPoints());
        assertEquals("12D3KooWfake", h.peerId());
        assertTrue(h.report().contains("OK: no problems found"), h.report());
    }

    @Test
    void notRegisteredAndOnionDownAreProblems() {
        asb.registered = false;
        asb.onionReachable = false;
        AsbHealth h = AsbHealth.check(rpc);
        assertFalse(h.isHealthy());
        assertTrue(h.problems().stream().anyMatch(p -> p.contains("rendezvous")), h.report());
        assertTrue(h.problems().stream().anyMatch(p -> p.contains("no taker can reach it")), h.report());
    }

    @Test
    void degradedOnionIsANote() {
        asb.onionProblem = "DescriptorUpload([Timeout(RetryError { doing: \"upload a hidden service descriptor\" })])";
        AsbHealth h = AsbHealth.check(rpc);
        assertTrue(h.isHealthy(), h.report());
        assertTrue(h.notes().stream().anyMatch(n -> n.contains("restart the ASB")), h.report());
    }

    @Test
    void runningSwapsAreMentioned() {
        asb.addSwap("s1", 100_000, "xmr lock transfer proof sent", false);
        AsbHealth h = AsbHealth.check(rpc);
        assertEquals(1, h.unfinishedSwaps());
        assertTrue(h.notes().stream().anyMatch(n -> n.contains("keep the ASB running")), h.report());
    }

    @Test
    void unreachableAsb() {
        AsbHealth h = AsbHealth.check(new AsbRpcClient(URI.create("http://127.0.0.1:9"), FakeAsb.PASSWORD));
        assertFalse(h.reachable());
        assertFalse(h.isHealthy());
        assertTrue(h.report().contains("NOT REACHABLE"), h.report());
    }

    @Test
    void newerVersionIsReported() throws Exception {
        com.sun.net.httpserver.HttpServer github =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/", ex -> {
            ex.getResponseHeaders().add("Location", "https://github.com/eigenwallet/core/releases/tag/5.3.0");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        github.start();
        try {
            URI url = URI.create("http://127.0.0.1:" + github.getAddress().getPort() + "/releases/latest");
            AsbHealth h = AsbHealth.check(rpc, "5.2.0", url);
            assertEquals("5.3.0", h.latestVersion());
            assertTrue(h.problems().stream().anyMatch(p -> p.contains("5.3.0 is available")), h.report());
            assertTrue(AsbHealth.check(rpc, "5.3.0", url).isHealthy());
        } finally {
            github.stop(0);
        }
    }
}
