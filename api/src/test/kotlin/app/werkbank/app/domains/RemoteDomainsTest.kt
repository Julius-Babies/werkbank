package app.werkbank.app.domains

import kotlin.test.Test
import kotlin.test.assertEquals

class RemoteDomainsTest {

    private val suffix = "wbspace.app"

    @Test
    fun `maps a remote host to its regular counterpart`() {
        assertEquals("api-shop.alice.wbspace.app", stripRemoteLabel("api-shop.alice.remote.wbspace.app", suffix))
        assertEquals("shop.alice.wbspace.app", stripRemoteLabel("shop.Alice.REMOTE.wbspace.app", suffix).lowercase())
    }

    @Test
    fun `leaves other hosts unchanged`() {
        listOf(
            "shop.alice.wbspace.app",
            "alice.remote.wbspace.app",
            "a.b.alice.remote.wbspace.app",
            "shop.alice.remote.example.com",
            "wbspace.app",
        ).forEach { assertEquals(it, stripRemoteLabel(it, suffix)) }
    }

    @Test
    fun `rewrites only host headers, keeping the port`() {
        val headers = mapOf(
            "Host" to listOf("shop.alice.remote.wbspace.app:443"),
            "X-Forwarded-Host" to listOf("shop.alice.remote.wbspace.app"),
            "Referer" to listOf("https://shop.alice.remote.wbspace.app/"),
        )

        assertEquals(
            mapOf(
                "Host" to listOf("shop.alice.wbspace.app:443"),
                "X-Forwarded-Host" to listOf("shop.alice.wbspace.app"),
                "Referer" to listOf("https://shop.alice.remote.wbspace.app/"),
            ),
            stripRemoteLabelFromHeaders(headers, suffix),
        )
    }
}
