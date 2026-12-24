package app.werkbank.app.certificates

import app.werkbank.shared.domains.REMOTE_LABEL
import app.werkbank.shared.domains.isDnsLabel
import app.werkbank.app.queue.certificate.CertificateQueue
import app.werkbank.database.User
import kotlin.time.Clock

/**
 * Single source of truth for the domains on a user's certificate. Issuance on sign-up and renewal
 * both go through here, so the certificate content cannot drift between the two paths.
 * [app.werkbank.app.dns.DnsRecordGenerator] creates A records for the same domains.
 */
class UserCertificateGenerator(
    private val domainSuffix: String,
    private val queue: CertificateQueue,
) {

    /** Every domain on the certificate of a user owning [projectKeys], in a stable order. */
    fun domainsFor(username: String, projectKeys: Collection<String>): List<String> {
        val projectDomains = projectKeys.mapNotNull { projectWildcard(username, it) }.distinct().sorted()
        return (userDomains(username) + projectDomains).take(MAX_DOMAINS)
    }

    fun userDomains(username: String): List<String> {
        val user = username.lowercase()
        return listOf("*.$user.$domainSuffix", "*.$user.$REMOTE_LABEL.$domainSuffix")
    }

    /**
     * The wildcard below the domain of a project, or null if [projectKey] is not a DNS label: the CA
     * rejects the whole order for a single invalid domain.
     */
    fun projectWildcard(username: String, projectKey: String): String? {
        val project = projectKey.lowercase()
        if (!isDnsLabel(project)) return null
        return "*.$project.${username.lowercase()}.$domainSuffix"
    }

    /** Queues a certificate for [user]. Returns false if an identical request is already waiting. */
    fun request(user: User, projectKeys: Collection<String>): Boolean = queue.submit(
        CertificateQueue.Request(
            domains = domainsFor(user.username, projectKeys),
            createdAt = Clock.System.now(),
            targetUser = user,
        )
    )

    companion object {
        /** Let's Encrypt rejects orders with more domains. */
        const val MAX_DOMAINS = 100

        /**
         * Usernames that would collide with a label used in [userDomains]: a user named "remote" owns
         * `<project>.remote.<suffix>`, which is also the remote domain of the user named `<project>`.
         */
        val RESERVED_USERNAMES = setOf(REMOTE_LABEL)

        fun isReservedUsername(username: String): Boolean = username.lowercase() in RESERVED_USERNAMES
    }
}
