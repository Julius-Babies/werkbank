package app.werkbank.app.jobs.dns_sync

import app.werkbank.app.jobs.dns_sync.DnsSyncJob.ProjectRef
import app.werkbank.app.jobs.dns_sync.DnsSyncJob.ServiceRef
import kotlin.test.Test
import kotlin.test.assertEquals

class DnsSyncJobTest {

    @Test
    fun `derives user, project and service domains like on creation`() {
        val domains = DnsSyncJob.requiredDomains(
            domainSuffix = "wbspace.app",
            usernames = listOf("Alice", "bob"),
            projects = listOf(ProjectRef("Alice", "Shop")),
            services = listOf(ServiceRef("Alice", "Shop", "api")),
        )

        assertEquals(
            setOf(
                "*.alice.wbspace.app",
                "*.bob.wbspace.app",
                "shop.alice.wbspace.app",
                "api-shop.alice.wbspace.app",
            ),
            domains,
        )
    }
}
