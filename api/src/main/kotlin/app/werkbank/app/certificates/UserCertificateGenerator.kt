package app.werkbank.app.certificates

import app.werkbank.app.queue.certificate.CertificateQueue
import app.werkbank.config.AppConfig
import app.werkbank.database.User
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.time.Clock

/**
 * Single source of truth for the domains on a user's certificate. Issuance on sign-up and renewal
 * both go through here, so the certificate content cannot drift between the two paths.
 */
class UserCertificateGenerator : KoinComponent {

    private val appConfig by inject<AppConfig>()
    private val queue by inject<CertificateQueue>()

    fun domainsFor(username: String): List<String> =
        listOf("*.${username.lowercase()}.${appConfig.domainSuffix}")

    /** Queues a certificate for [user]. Returns false if an identical request is already waiting. */
    fun request(user: User): Boolean = queue.submit(
        CertificateQueue.Request(
            domains = domainsFor(user.username),
            createdAt = Clock.System.now(),
            targetUser = user,
        )
    )
}
