package app.werkbank.app.certificates

import app.werkbank.app.queue.certificate.CertificateQueue
import app.werkbank.database.User
import kotlin.time.Clock

/**
 * Single source of truth for the domains on a user's certificate. Issuance on sign-up and renewal
 * both go through here, so the certificate content cannot drift between the two paths.
 * [app.werkbank.app.dns.DnsRecordGenerator] creates an A record for every domain listed here.
 */
class UserCertificateGenerator(
    private val domainSuffix: String,
    private val queue: CertificateQueue,
) {

    fun domainsFor(username: String): List<String> {
        val user = username.lowercase()
        return listOf("*.$user.$domainSuffix", "*.$user.external-user.$domainSuffix")
    }

    /** Queues a certificate for [user]. Returns false if an identical request is already waiting. */
    fun request(user: User): Boolean = queue.submit(
        CertificateQueue.Request(
            domains = domainsFor(user.username),
            createdAt = Clock.System.now(),
            targetUser = user,
        )
    )
}
