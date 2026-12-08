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
}
