package app.homeserver.configurator

import app.homeserver.configurator.core.digest
import app.homeserver.configurator.core.toHex
import app.homeserver.configurator.homedroid.ReleaseParser
import app.homeserver.configurator.homedroid.Sha256Sums
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HomedroidReleaseTest {
    private fun release(vararg names: String) = ReleaseParser.parse(
        """{"tag_name":"v2.1.0","name":"Homedroid 2.1.0","draft":false,"unknown":{"x":1},"assets":[${
            names.joinToString { """{"name":"$it","size":10,"browser_download_url":"https://github.com/x/$it","digest":null}""" }
        }]}""",
    )

    private val all = arrayOf(
        "SHA256SUMS", "homedroid-2.1.0-armeabi-v7a.apk", "homedroid-2.1.0-universal.apk",
        "homedroid-2.1.0-x86_64.apk", "homedroid-2.1.0-arm64-v8a.apk", "SHA256SUMS-desktop.txt",
    )

    @Test fun `parses tag and ignores unknown fields`() = assertEquals("2.1.0", release(*all).version)

    @Test fun `prefers arm64 regardless of asset order`() = assertEquals(
        "homedroid-2.1.0-arm64-v8a.apk", ReleaseParser.selectApk(release(*all), listOf("arm64-v8a", "armeabi-v7a", "armeabi"))?.name,
    )

    @Test fun `falls back to universal`() = assertEquals(
        "homedroid-2.1.0-universal.apk",
        ReleaseParser.selectApk(release("homedroid-2.1.0-x86_64.apk", "homedroid-2.1.0-universal.apk"), listOf("arm64-v8a"))?.name,
    )

    @Test fun `never picks a foreign architecture`() =
        assertNull(ReleaseParser.selectApk(release("homedroid-2.1.0-x86_64.apk"), listOf("arm64-v8a")))

    @Test fun `x86_64 file is not mistaken for x86`() =
        assertNull(ReleaseParser.selectApk(release("homedroid-2.1.0-x86_64.apk"), listOf("x86")))

    @Test fun `uses app checksums, not desktop ones`() =
        assertEquals("SHA256SUMS", ReleaseParser.checksumAsset(release("SHA256SUMS-desktop.txt", "SHA256SUMS"))?.name)

    @Test fun `parses text and binary checksum lines`() {
        val a = "a".repeat(64)
        val b = "B".repeat(64)
        val sums = Sha256Sums.parse("$a  one.apk\r\n$b *dist/two.apk\nśmieci\n\n1234  short.apk\n")
        assertEquals(mapOf("one.apk" to a, "two.apk" to b.lowercase()), sums)
    }

    @Test fun `accepts matching file and deletes corrupted one`() {
        val file = File.createTempFile("apk", ".apk").apply { writeText("treść") }
        assertTrue(Sha256Sums.verifyOrDelete(file, digest("SHA-256", "treść".toByteArray()).toHex().uppercase()))
        assertTrue(file.exists())
        assertFalse(Sha256Sums.verifyOrDelete(file, "0".repeat(64)))
        assertFalse(file.exists())
    }

    @Test fun `compares versions numerically`() {
        assertTrue(ReleaseParser.isNewer("2.10.0", "2.9.9"))
        assertTrue(ReleaseParser.isNewer("v2.1", "2.0.5"))
        assertTrue(ReleaseParser.isNewer("1.0.0", "1.0.0-beta"))
        assertFalse(ReleaseParser.isNewer("2.1.0", "2.1.0"))
        assertFalse(ReleaseParser.isNewer("2.1.0", "2.1.0.1"))
    }
}
