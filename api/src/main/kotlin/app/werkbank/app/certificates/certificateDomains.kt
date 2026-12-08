package app.werkbank.app.certificates

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

private const val SAN_DNS_NAME = 2

/**
 * The DNS names (subject alternative names) of the leaf certificate in a PEM chain, lowercased.
 * Empty if the PEM cannot be parsed.
 */
fun certificateDomains(pemBytes: ByteArray): Set<String> = try {
    val leaf = CertificateFactory.getInstance("X.509")
        .generateCertificates(ByteArrayInputStream(pemBytes))
        .firstOrNull() as? X509Certificate
    leaf?.subjectAlternativeNames
        .orEmpty()
        .filter { it[0] == SAN_DNS_NAME }
        .map { (it[1] as String).lowercase() }
        .toSet()
} catch (_: Exception) {
    emptySet()
}
