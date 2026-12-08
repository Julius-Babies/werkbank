package app.werkbank.app.certificates

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UserCertificateGeneratorTest {

    @Test
    fun `reserves remote regardless of case`() {
        assertTrue(UserCertificateGenerator.isReservedUsername("remote"))
        assertTrue(UserCertificateGenerator.isReservedUsername("Remote"))
        assertFalse(UserCertificateGenerator.isReservedUsername("remotely"))
    }
}
