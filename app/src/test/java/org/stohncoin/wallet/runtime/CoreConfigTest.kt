package org.stohncoin.wallet.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The generated stohn.conf.
 *
 * Core treats `rpcbind` — with addnode, connect, port, bind, rpcport and wallet — as a
 * network-only option: a value at the top level belongs to mainnet, and a `-testnet` start then
 * dies with
 *
 *     Error: Config setting for -rpcbind only applied on test network when in [test] section.
 *
 * That is the line the node screen showed, and it is why every testnet start failed, so the file
 * is pinned here instead of being left to whatever a future edit does to it.
 */
class CoreConfigTest {
    private val config = RuntimeBackend.coreConfig()
    private val networkOnly = setOf("addnode", "connect", "port", "bind", "rpcport", "rpcbind", "wallet")

    @Test
    fun noNetworkOnlyOptionSitsAboveTheSections() {
        val aboveSections = config.substringBefore("[main]").lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { it.substringBefore('=').trim() }
        val offenders = aboveSections.filter { it in networkOnly }

        assertEquals("network-only options must sit under a network section: $offenders", emptyList<String>(), offenders)
    }

    @Test
    fun eachNetworkBindsRpcToLoopback() {
        assertTrue(config.contains("[main]\nrpcbind=127.0.0.1"))
        assertTrue(config.contains("[test]\nrpcbind=127.0.0.1"))
    }

    @Test
    fun sharedSettingsStayAboveTheSections() {
        val shared = config.substringBefore("[main]").lines().map { it.trim() }

        listOf("server=1", "daemon=0", "listen=0", "discover=1", "rpcallowip=127.0.0.1")
            .forEach { setting -> assertTrue("$setting must stay shared", setting in shared) }
    }

    @Test
    fun inboundListeningIsOffByDefaultAndCanBeEnabled() {
        assertTrue("outbound-only is the default", config.contains("listen=0"))
        assertTrue(
            "the opt-in setting must switch inbound listening on",
            RuntimeBackend.coreConfig(inboundListen = true).contains("listen=1")
        )
    }

    @Test
    fun txindexIsOffBecauseTheWalletNeverReadsRawTransactions() {
        assertTrue(
            "txindex slows the first sync and blocks pruned starts",
            config.lines().none { it.trim().startsWith("txindex") }
        )
    }

    @Test
    fun mainnetSkipsOldScriptChecksAtTheBuiltInCheckpoint() {
        val mainSection = config.substringAfter("[main]").substringBefore("[test]")
        assertTrue(
            "assumevalid must match Stohn Core v3.2's height 185000 mainnet checkpoint",
            "assumevalid=94b261ebd60ca8b6120a33fc3cc6921e45a8cf70b15df3342f1929fe5b09ac12" in mainSection
        )
        assertTrue("testnet must not get mainnet's assumevalid", "assumevalid" !in config.substringAfter("[test]"))
    }

    /**
     * Stohn mainnet's chain parameters name no DNS seeds and testnet ships none at all, so
     * `dnsseed=1` resolved nothing and only made the config look like it had a bootstrap it does
     * not have. Every bootstrap peer — the verified IPs and the DNS seeder hostname — is passed
     * as `-addnode`, and Core resolves the hostname on each connection attempt.
     */
    @Test
    fun noDnsSeedOptionIsSetBecauseStohnPublishesNoDnsSeeds() {
        assertTrue("dnsseed must not be set", config.lines().none { it.trim().startsWith("dnsseed") })
    }
}
