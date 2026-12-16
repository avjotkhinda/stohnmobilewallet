package org.stohncoin.wallet.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.runtime.TestnetPeer
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SeedConnectionSelfTestTest {

    @Test
    fun mainnetTargetsIncludeBundledFixedSeedsAndCustomPeer() {
        val targets = SeedConnectionSelfTest.targets(
            RuntimeBackend.Network.MAINNET,
            "203.0.113.7:37218",
        )

        val seeds = SeedConnectionSelfTest.MAINNET_SEEDS.size
        val fixed = SeedConnectionSelfTest.MAINNET_FIXED_PEERS.size
        assertEquals(seeds + fixed + 1, targets.size)
        assertTrue(targets.take(seeds).all { it.label == "bundled seed" })
        assertTrue(targets.subList(seeds, seeds + fixed).all { it.label == "fixed peer" })
        assertEquals(SeedConnectionSelfTest.MAINNET_PORT, targets.first().port)
        val custom = targets.last()
        assertEquals("custom peer", custom.label)
        assertEquals("203.0.113.7", custom.host)
        assertEquals(37218, custom.port)
    }

    @Test
    fun testnetTargetsOnlyIncludeCustomPeer() {
        assertTrue(SeedConnectionSelfTest.targets(RuntimeBackend.Network.TESTNET, null).isEmpty())

        val targets = SeedConnectionSelfTest.targets(
            RuntimeBackend.Network.TESTNET,
            "testnet.example.org",
        )
        assertEquals(1, targets.size)
        assertEquals("custom peer", targets[0].label)
        assertEquals("testnet.example.org", targets[0].host)
        assertEquals(SeedConnectionSelfTest.TESTNET_PORT, targets[0].port)
    }

    @Test
    fun parsePeerKeepsAPeerThatFailsValidation() {
        assertEquals("node_bad.example" to 47218, SeedConnectionSelfTest.parsePeer("node_bad.example:47218", 47218))
        assertEquals("node:abc" to 47218, SeedConnectionSelfTest.parsePeer("node:abc", 47218))
        assertEquals("http://node" to 47218, SeedConnectionSelfTest.parsePeer("http://node", 47218))
    }

    @Test
    fun runReportsACustomPeerThatValidationRejects() = runBlocking {
        val rejected = "node_bad.example:47218"
        var accepted = true
        try {
            TestnetPeer.normalize(rejected)
        } catch (_: IllegalArgumentException) {
            accepted = false
        }
        assertFalse("expected TestnetPeer to reject $rejected", accepted)

        val report = SeedConnectionSelfTest.run(
            network = RuntimeBackend.Network.TESTNET,
            customPeer = rejected,
            resolver = { Result.failure(UnknownHostException("unable to resolve host")) },
            connector = { _, _, _ -> error("TCP should not run when DNS fails") },
        )

        assertTrue(report.contains("Custom peer: $rejected"))
        assertTrue(report.contains("[1/1] custom peer: node_bad.example:47218"))
        assertTrue(report.contains("DNS: FAILED"))
    }

    @Test
    fun parsePeerAcceptsBracketedIpv6WithPort() {
        val parsed = SeedConnectionSelfTest.parsePeer("[2001:db8::1]:47218", SeedConnectionSelfTest.TESTNET_PORT)
        assertEquals("2001:db8::1" to 47218, parsed)
    }

    @Test
    fun runReportsNoBundledSeedsOnTestnetWithoutPeer() = runBlocking {
        val report = SeedConnectionSelfTest.run(RuntimeBackend.Network.TESTNET, null)

        assertTrue(report.contains("Network: Testnet"))
        assertTrue(report.contains("no DNS or fixed seeds"))
        assertTrue(report.contains("Custom peer: none"))
        assertTrue(report.contains("No seed or peer targets to probe for this network."))
        assertTrue(report.contains("cannot test reachability without a custom peer"))
    }

    @Test
    fun runReportsDnsFailureAndSkipsTcp() = runBlocking {
        val report = SeedConnectionSelfTest.run(
            network = RuntimeBackend.Network.TESTNET,
            customPeer = "bad.example.org",
            resolver = { Result.failure(UnknownHostException("unable to resolve host")) },
            connector = { _, _, _ -> error("TCP should not run when DNS fails") },
        )

        assertTrue(report.contains("custom peer: bad.example.org:${SeedConnectionSelfTest.TESTNET_PORT}"))
        assertTrue(report.contains("DNS: FAILED"))
        assertTrue(report.contains("DNS lookup failed"))
        assertTrue(report.contains("TCP: skipped (no resolved addresses)"))
    }

    @Test
    fun runReportsTcpSuccessAndFailureForResolvedAddresses() = runBlocking {
        val report = SeedConnectionSelfTest.run(
            network = RuntimeBackend.Network.TESTNET,
            customPeer = "node.example.org:47218",
            resolver = { Result.success(listOf("203.0.113.10", "203.0.113.11")) },
            connector = { host, _, _ ->
                if (host == "203.0.113.10") Result.success(Unit)
                else Result.failure(java.net.ConnectException("Connection refused"))
            },
        )

        assertTrue(report.contains("DNS: resolved 2 address(es): 203.0.113.10, 203.0.113.11"))
        assertTrue(report.contains("TCP 203.0.113.10:47218: OK (connected)"))
        assertTrue(report.contains("TCP 203.0.113.11:47218: FAILED"))
        assertTrue(report.contains("Connection refused"))
    }

    @Test
    fun reachabilitySaysSuccessIsNotACompatibilityCheck() = runBlocking {
        val result = SeedConnectionSelfTest.probePeer(
            host = "node.example.org",
            port = SeedConnectionSelfTest.TESTNET_PORT,
            resolver = { Result.success(listOf("203.0.113.10")) },
            connector = { _, _, _ -> Result.success(Unit) },
        )

        val message = SeedConnectionSelfTest.reachability(result)
        assertTrue(message.contains("Reached node.example.org:47218 over TCP"))
        assertTrue(message.contains("does not confirm a compatible Stohn peer"))
    }

    @Test
    fun reachabilityExplainsRefusedAndTimeout() = runBlocking {
        val refused = SeedConnectionSelfTest.probePeer(
            host = "203.0.113.10",
            port = SeedConnectionSelfTest.TESTNET_PORT,
            resolver = { Result.failure(UnknownHostException("unused")) },
            connector = { _, _, _ -> Result.failure(java.net.ConnectException("Connection refused")) },
        )
        assertTrue(SeedConnectionSelfTest.reachability(refused).contains("refused the connection"))

        val timedOut = SeedConnectionSelfTest.probePeer(
            host = "node.example.org",
            port = SeedConnectionSelfTest.TESTNET_PORT,
            resolver = { Result.success(listOf("203.0.113.10")) },
            connector = { _, _, _ -> Result.failure(java.net.SocketTimeoutException("connect timed out")) },
        )
        assertTrue(SeedConnectionSelfTest.reachability(timedOut).contains("No TCP answer"))
    }

    @Test
    fun reachabilityExplainsDnsFailure() = runBlocking {
        val result = SeedConnectionSelfTest.probePeer(
            host = "bad.example.org",
            port = SeedConnectionSelfTest.TESTNET_PORT,
            resolver = { Result.failure(UnknownHostException("unable to resolve host")) },
            connector = { _, _, _ -> error("TCP should not run when DNS fails") },
        )

        val message = SeedConnectionSelfTest.reachability(result)
        assertTrue(message.contains("Could not resolve bad.example.org"))
        assertTrue(message.contains("DNS lookup failed"))
    }

    @Test
    fun summaryExplainsCustomPeerDnsFailure() = runBlocking {
        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.TESTNET,
            customPeer = "bad.example.org",
            resolver = { Result.failure(UnknownHostException("unable to resolve host")) },
            connector = { _, _, _ -> error("TCP should not run when DNS fails") },
        )

        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(summary.contains("Could not resolve bad.example.org"))
        assertTrue(summary.contains("DNS lookup failed"))
    }

    @Test
    fun summaryReportsCustomPeerTimeout() = runBlocking {
        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.TESTNET,
            customPeer = "node.example.org",
            resolver = { Result.success(listOf("203.0.113.10")) },
            connector = { _, _, _ -> Result.failure(java.net.SocketTimeoutException("connect timed out")) },
        )

        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(summary.contains("node.example.org:${SeedConnectionSelfTest.TESTNET_PORT}"))
        assertTrue(summary.contains("timed out"))
    }

    @Test
    fun summaryReportsCustomPeerRefused() = runBlocking {
        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.TESTNET,
            customPeer = "node.example.org",
            resolver = { Result.success(listOf("203.0.113.10")) },
            connector = { _, _, _ -> Result.failure(java.net.ConnectException("Connection refused")) },
        )

        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(summary.contains("refused the connection"))
    }

    @Test
    fun summaryReportsCustomPeerReachable() = runBlocking {
        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.TESTNET,
            customPeer = "node.example.org:47218",
            resolver = { Result.success(listOf("203.0.113.10")) },
            connector = { _, _, _ -> Result.success(Unit) },
        )

        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(summary.contains("node.example.org:47218 is reachable"))
        assertTrue(summary.contains("restart the node"))
    }

    @Test
    fun summaryReportsNothingToTestOnTestnetWithoutPeer() = runBlocking {
        val result = SeedConnectionSelfTest.probe(RuntimeBackend.Network.TESTNET, null)

        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(summary.contains("no bundled seeds to test"))
        assertTrue(summary.contains("Set a custom peer"))
    }

    @Test
    fun mainnetTargetsProbeEveryFixedPeerWhenNoCustomPeerIsSaved() {
        val targets = SeedConnectionSelfTest.targets(RuntimeBackend.Network.MAINNET, null)

        val seeds = SeedConnectionSelfTest.MAINNET_SEEDS.size
        val fixed = SeedConnectionSelfTest.MAINNET_FIXED_PEERS.size
        assertEquals(seeds + fixed, targets.size)
        val fixedTargets = targets.filter { it.label == "fixed peer" }
        assertEquals(SeedConnectionSelfTest.MAINNET_FIXED_PEERS, fixedTargets.map { it.host })
        assertTrue(fixedTargets.all { it.port == SeedConnectionSelfTest.MAINNET_PORT })
    }

    @Test
    fun fixedPeersStayInTheProbeBesideASavedCustomPeer() {
        val targets = SeedConnectionSelfTest.targets(RuntimeBackend.Network.MAINNET, "203.0.113.7:37218")

        assertEquals(
            SeedConnectionSelfTest.MAINNET_FIXED_PEERS,
            targets.filter { it.label == "fixed peer" }.map { it.host }
        )
        assertEquals("custom peer", targets.last().label)
    }

    @Test
    fun reportNamesTheFixedPeerCoreDialsWithoutACustomPeer() = runBlocking {
        val report = SeedConnectionSelfTest.run(
            network = RuntimeBackend.Network.MAINNET,
            customPeer = null,
            resolver = { host -> Result.success(listOf(host)) },
            connector = { _, _, _ -> Result.success(Unit) },
        )

        assertTrue(
            report.contains(
                "Fixed peers: 64.23.178.66:${SeedConnectionSelfTest.MAINNET_PORT}, " +
                    "146.190.125.233:${SeedConnectionSelfTest.MAINNET_PORT}"
            )
        )
        assertTrue(report.contains("fixed peer: 64.23.178.66:${SeedConnectionSelfTest.MAINNET_PORT}"))
        assertTrue(report.contains("fixed peer: 146.190.125.233:${SeedConnectionSelfTest.MAINNET_PORT}"))
    }

    @Test
    fun summaryReportsAReachableFixedPeer() = runBlocking {
        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.MAINNET,
            customPeer = null,
            resolver = { host -> Result.success(listOf(host)) },
            connector = { _, _, _ -> Result.success(Unit) },
        )

        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(
            summary.contains(
                "Fixed peers 64.23.178.66:${SeedConnectionSelfTest.MAINNET_PORT} and " +
                    "146.190.125.233:${SeedConnectionSelfTest.MAINNET_PORT} are reachable"
            )
        )
        assertTrue(summary.contains("restart the node"))
    }

    @Test
    fun summaryExplainsAFailedFixedPeerAndNamesTheWorkingOne() = runBlocking {
        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.MAINNET,
            customPeer = null,
            resolver = { host -> Result.success(listOf(host)) },
            connector = { host, _, _ ->
                if (host == "64.23.178.66") Result.failure(java.net.ConnectException("Connection refused"))
                else Result.success(Unit)
            },
        )

        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(summary.contains("Fixed peer 146.190.125.233:${SeedConnectionSelfTest.MAINNET_PORT} is reachable"))
        assertTrue(summary.contains("fixed peer 64.23.178.66:${SeedConnectionSelfTest.MAINNET_PORT} refused the connection"))
        assertTrue(summary.contains("retries the other automatically"))
    }

    @Test
    fun summaryAddsSeedCountWhenTheCustomPeerFailsOnMainnet() = runBlocking {
        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.MAINNET,
            customPeer = "203.0.113.7",
            resolver = { host -> Result.success(listOf(host)) },
            connector = { host, _, _ ->
                if (host == "203.0.113.7") Result.failure(java.net.ConnectException("Connection refused")) else Result.success(Unit)
            },
        )

        val seeds = SeedConnectionSelfTest.MAINNET_SEEDS.size
        val summary = SeedConnectionSelfTest.summary(result)
        assertTrue(summary.contains("refused the connection"))
        assertTrue(summary.contains("Bundled seeds: $seeds of $seeds responded"))
    }

    @Test
    fun probeHasEveryTargetInFlightAtTheSameTime() = runBlocking {
        val planned = SeedConnectionSelfTest.targets(RuntimeBackend.Network.MAINNET, "203.0.113.7:37218")
        // Each probe waits for all the others to arrive. Sequential probing never releases the
        // latch, so the attempts fail and the peak count stays at one.
        val arrived = CountDownLatch(planned.size)
        val peak = AtomicInteger(0)

        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.MAINNET,
            customPeer = "203.0.113.7:37218",
            resolver = { host -> Result.success(listOf(host)) },
            connector = { _, _, _ ->
                peak.incrementAndGet()
                arrived.countDown()
                if (arrived.await(5, TimeUnit.SECONDS)) Result.success(Unit)
                else Result.failure(IllegalStateException("probes did not overlap"))
            },
        )

        assertEquals(planned.size, peak.get())
        assertTrue(result.targets.all { target -> target.tcpAttempts.all { it.ok } })
    }

    @Test
    fun probeKeepsTheDeclaredOrderWhenTheFirstTargetIsSlowest() = runBlocking {
        val planned = SeedConnectionSelfTest.targets(RuntimeBackend.Network.MAINNET, "203.0.113.7:37218")
        val slowest = planned.first().host

        val result = SeedConnectionSelfTest.probe(
            network = RuntimeBackend.Network.MAINNET,
            customPeer = "203.0.113.7:37218",
            resolver = { host -> Result.success(listOf(host)) },
            connector = { host, _, _ ->
                if (host == slowest) Thread.sleep(300)
                Result.success(Unit)
            },
        )

        assertEquals(planned.map { it.host }, result.targets.map { it.target.host })
        assertEquals(planned.map { it.label }, result.targets.map { it.target.label })
        assertTrue(result.targets.first().dnsError == null)
    }
}
