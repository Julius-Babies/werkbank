package app.werkbank.app.domains

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProjectHostTest {

    @Test
    fun `parses project and service domains`() {
        assertEquals(ProjectHost("alice", "shop"), ProjectHost.parse("shop.alice"))
        assertEquals(ProjectHost("alice", "my-shop", serviceKey = "api"), ProjectHost.parse("api-my-shop.alice"))
    }

    @Test
    fun `a subdomain may contain hyphens and never names a service`() {
        assertEquals(ProjectHost("alice", "shop", subdomain = "api-service"), ProjectHost.parse("API-Service.shop.alice"))
        assertEquals(ProjectHost("alice", "my-shop", subdomain = "api"), ProjectHost.parse("api.my-shop.alice"))
    }

    @Test
    fun `rejects any other form`() {
        listOf("alice", "a.b.shop.alice", ".alice", "a..alice", "").forEach { assertNull(ProjectHost.parse(it), it) }
    }

    @Test
    fun `remote hosts address the same project`() {
        val host = stripRemoteLabel("shop.alice.remote.wbspace.app", "wbspace.app").removeSuffix(".wbspace.app")
        assertEquals(ProjectHost("alice", "shop"), ProjectHost.parse(host))
    }
}
