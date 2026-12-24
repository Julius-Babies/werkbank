package app.werkbank.app.certificates

import app.werkbank.app.queue.certificate.CertificateQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UserCertificateGeneratorTest {

    private val generator = UserCertificateGenerator("wbspace.app", CertificateQueue())

    @Test
    fun `lists a wildcard per project independent of their order`() {
        val expected = listOf(
            "*.alice.wbspace.app",
            "*.alice.remote.wbspace.app",
            "*.blog.alice.wbspace.app",
            "*.shop.alice.wbspace.app",
        )
        assertEquals(expected, generator.domainsFor("Alice", listOf("Shop", "blog")))
        assertEquals(expected, generator.domainsFor("Alice", listOf("blog", "Shop")))
    }

    @Test
    fun `skips project keys that are not a DNS label`() {
        val invalid = listOf("my_shop", "my shop", "a.b", "-shop", "shop-", "", "a".repeat(64))
        assertEquals(generator.userDomains("Alice"), generator.domainsFor("Alice", invalid))
    }

    @Test
    fun `stays within the domain limit and keeps the user domains`() {
        val domains = generator.domainsFor("Alice", (1..200).map { "project-$it" })
        assertEquals(UserCertificateGenerator.MAX_DOMAINS, domains.size)
        assertTrue(domains.containsAll(generator.userDomains("Alice")))
    }

    @Test
    fun `reserves remote regardless of case`() {
        assertTrue(UserCertificateGenerator.isReservedUsername("remote"))
        assertTrue(UserCertificateGenerator.isReservedUsername("Remote"))
        assertFalse(UserCertificateGenerator.isReservedUsername("remotely"))
    }
}
