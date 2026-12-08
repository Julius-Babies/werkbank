package app.werkbank.app.certificates

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CertificateDomainsTest {

    @Test
    fun `reads the lowercased DNS names of the certificate`() {
        val pem = javaClass.getResourceAsStream("/certificates/wildcard.pem")!!.readBytes()

        assertEquals(setOf("*.alice.wbspace.app", "*.alice.remote.wbspace.app"), certificateDomains(pem))
    }

    @Test
    fun `returns no domains for unparsable input`() {
        assertTrue(certificateDomains("not a certificate".encodeToByteArray()).isEmpty())
    }
}
