package org.stohncoin.wallet.runtime

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * The release steps in docs/ARCHITECTURE.md, run end to end: a payload carrying
 * `mainnet-peer`/`testnet-peer` lines is signed through `tools/sign-runtime-manifest.sh` with a
 * throwaway P-256 key, and the app's own verifier has to accept it and return exactly those peers.
 */
class PeerPublishSigningTest {
    @get:Rule val temp = TemporaryFolder()

    private fun run(vararg command: String): ByteArray {
        val process = ProcessBuilder(*command)
            .directory(repoRoot())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "timed out: ${command.toList()}" }
        check(process.exitValue() == 0) {
            "command failed (${command.toList()}): ${String(output, Charsets.UTF_8)}"
        }
        return output
    }

    private fun repoRoot(): File {
        var dir = File("").absoluteFile
        while (!File(dir, "tools/sign-runtime-manifest.sh").exists()) {
            dir = dir.parentFile ?: error("repo root not found from ${File("").absolutePath}")
        }
        return dir
    }

    @Test
    fun aPayloadSignedByTheReleaseScriptVerifiesWithItsPeers() {
        val key = File(temp.root, "release-private.pem")
        run("openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key.absolutePath)
        val publicDer = File(temp.root, "release-public.der")
        run("openssl", "ec", "-in", key.absolutePath, "-pubout", "-outform", "DER", "-out", publicDer.absolutePath)
        val publicKeyB64 = Base64.getEncoder().encodeToString(publicDer.readBytes())

        val pins = RuntimePins(
            version = 3,
            coreVersion = "3.2",
            coreUrl = "https://example.invalid/core.tar.gz",
            coreSha256 = "a".repeat(64),
            debianVersion = "bookworm-arm64-default-20261110_05:24",
            debianUrl = "https://example.invalid/rootfs.tar.xz",
            debianSha256 = "b".repeat(64),
            nativeCoreSha256 = "",
            nativeWalletToolSha256 = "",
            mainnetPeers = listOf("38.183.46.128", "node.example.org:37218"),
            testnetPeers = listOf("[2001:db8::1]:47218")
        )
        val payload = File(temp.root, "manifest.payload")
        payload.writeBytes(SignedRuntimeManifest.canonical(pins))

        val document = run(
            "bash",
            File(repoRoot(), "tools/sign-runtime-manifest.sh").absolutePath,
            payload.absolutePath,
            key.absolutePath
        )

        val verified = SignedRuntimeManifest.verifyDocument(document, publicKeyB64)
        assertEquals(3, verified.version)
        assertEquals(pins.mainnetPeers, verified.mainnetPeers)
        assertEquals(pins.testnetPeers, verified.testnetPeers)
    }
}
