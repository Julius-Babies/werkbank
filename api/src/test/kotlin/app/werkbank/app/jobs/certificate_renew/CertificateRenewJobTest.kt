package app.werkbank.app.jobs.certificate_renew

import app.werkbank.app.jobs.certificate_renew.CertificateRenewJob.RenewalReason
import app.werkbank.app.jobs.certificate_renew.CertificateRenewJob.ServedCertificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class CertificateRenewJobTest {

    private val deadline = Instant.parse("2026-12-15T00:00:00Z")
    private val required = listOf("*.alice.wbspace.app", "*.alice.remote.wbspace.app")

    private fun served(validFor: Int, vararg domains: String) =
        ServedCertificate(deadline + validFor.days, domains.toSet())

    @Test
    fun `renews when the user has no valid certificate`() {
        assertEquals(RenewalReason.Missing, CertificateRenewJob.renewalReason(null, required, deadline))
    }

    @Test
    fun `renews when the certificate expires before the deadline`() {
        val certificate = served(validFor = 0, *required.toTypedArray())
        assertEquals(RenewalReason.Expiring, CertificateRenewJob.renewalReason(certificate, required, deadline))
    }

    @Test
    fun `renews when a required domain is missing`() {
        val certificate = served(validFor = 30, "*.alice.wbspace.app")
        assertEquals(RenewalReason.DomainsMissing, CertificateRenewJob.renewalReason(certificate, required, deadline))
    }

    @Test
    fun `keeps a valid certificate covering all domains, even with extra ones`() {
        val certificate = served(validFor = 30, *required.toTypedArray(), "old.alice.wbspace.app")
        assertNull(CertificateRenewJob.renewalReason(certificate, required, deadline))
    }
}
