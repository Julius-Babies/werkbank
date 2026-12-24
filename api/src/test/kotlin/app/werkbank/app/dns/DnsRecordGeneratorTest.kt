package app.werkbank.app.dns

import app.werkbank.app.certificates.UserCertificateGenerator
import app.werkbank.app.dns.DnsRecordGenerator.ProjectRef
import app.werkbank.app.dns.DnsRecordGenerator.ServiceRef
import app.werkbank.app.queue.certificate.CertificateQueue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DnsRecordGeneratorTest {

    private class RecordingDnsManager : DnsManager {
        val created = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        override suspend fun createRecord(domain: String) { created += domain }
        override suspend fun deleteRecord(domain: String) { deleted += domain }
        override suspend fun ensureRecords(domains: Collection<String>) = emptyList<String>()
        override suspend fun createTxtRecord(domain: String, content: String) = Unit
        override suspend fun deleteTxtRecord(domain: String) = Unit
    }

    private val dnsManager = RecordingDnsManager()
    private val certificateGenerator = UserCertificateGenerator("wbspace.app", CertificateQueue())
    private val generator = DnsRecordGenerator("wbspace.app", dnsManager, certificateGenerator)

    @Test
    fun `creates a record for every certificate domain of user and project`() = runTest {
        generator.createUserRecords("Alice")
        generator.createProjectRecords("Alice", "Shop")

        assertTrue(dnsManager.created.containsAll(certificateGenerator.domainsFor("Alice", listOf("Shop"))))
    }

    @Test
    fun `sync requires exactly what creation creates`() = runTest {
        generator.createUserRecords("Alice")
        generator.createProjectRecords("Alice", "Shop")
        generator.createServiceRecord("Alice", "Shop", "api")

        val required = generator.requiredDomains(
            usernames = listOf("Alice"),
            projects = listOf(ProjectRef("Alice", "Shop")),
            services = listOf(ServiceRef("Alice", "Shop", "api")),
        )

        assertEquals(dnsManager.created.toSet(), required)
        assertEquals(
            setOf(
                "*.alice.wbspace.app",
                "*.alice.remote.wbspace.app",
                "shop.alice.wbspace.app",
                "*.shop.alice.wbspace.app",
                "api-shop.alice.wbspace.app",
            ),
            required,
        )
    }

    @Test
    fun `deleting a project removes its own and its service records`() = runTest {
        generator.deleteProjectRecords("Alice", "Shop", listOf("api", "web"))

        assertEquals(
            listOf(
                "shop.alice.wbspace.app",
                "*.shop.alice.wbspace.app",
                "api-shop.alice.wbspace.app",
                "web-shop.alice.wbspace.app",
            ),
            dnsManager.deleted,
        )
    }
}
