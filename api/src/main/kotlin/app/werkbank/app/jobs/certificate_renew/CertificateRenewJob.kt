package app.werkbank.app.jobs.certificate_renew

import app.werkbank.app.certificates.UserCertificateGenerator
import app.werkbank.app.certificates.certificateDomains
import app.werkbank.app.jobs.PeriodicJob
import app.werkbank.database.Certificates
import app.werkbank.database.DatabaseManager
import app.werkbank.database.Projects
import app.werkbank.database.User
import io.opentelemetry.kotlin.tracing.Span
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Queues a new certificate for every user whose served certificate is missing, expires within
 * [RENEW_BEFORE_EXPIRY] or lacks a domain [UserCertificateGenerator] requires (e.g. after a project
 * was added). The lead time leaves room for a slow ACME order to succeed.
 */
class CertificateRenewJob : PeriodicJob(
    name = "certificate-renew",
    interval = 6.hours,
), KoinComponent {

    private val db by inject<DatabaseManager>()
    private val userCertificateGenerator by inject<UserCertificateGenerator>()
    private val logger = LoggerFactory.getLogger(CertificateRenewJob::class.java)

    override suspend fun execute(span: Span) {
        val now = Clock.System.now()
        val deadline = now + RENEW_BEFORE_EXPIRY

        val renewals = db.query {
            // Same pick as ServerKeyManager: the valid certificate with the longest remaining validity.
            val served = Certificates.selectAll()
                .where { Certificates.validUntil greater now }
                .map { row ->
                    row[Certificates.user].value to ServedCertificate(
                        validUntil = row[Certificates.validUntil],
                        domains = certificateDomains(row[Certificates.certificate].bytes),
                    )
                }
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, certificates) -> certificates.maxBy { it.validUntil } }

            val projectKeysByOwner = Projects.select(Projects.owner, Projects.projectKey)
                .groupBy({ it[Projects.owner].value }, { it[Projects.projectKey] })

            User.all().mapNotNull { user ->
                val projectKeys = projectKeysByOwner[user.id.value].orEmpty()
                val reason = renewalReason(
                    served = served[user.id.value],
                    requiredDomains = userCertificateGenerator.domainsFor(user.username, projectKeys),
                    deadline = deadline,
                ) ?: return@mapNotNull null
                Renewal(user, projectKeys, reason)
            }
        }

        span.setLongAttribute("certificate.renewals", renewals.size.toLong())
        if (renewals.isEmpty()) return

        renewals.forEach { (user, projectKeys, reason) ->
            logger.info("Renewing certificate for {}: {}", user.username, reason)
            userCertificateGenerator.request(user, projectKeys)
        }
    }

    private data class Renewal(val user: User, val projectKeys: List<String>, val reason: RenewalReason)

    data class ServedCertificate(val validUntil: Instant, val domains: Set<String>)

    enum class RenewalReason { Missing, Expiring, DomainsMissing }

    companion object {
        private val RENEW_BEFORE_EXPIRY = 7.days

        fun renewalReason(
            served: ServedCertificate?,
            requiredDomains: List<String>,
            deadline: Instant,
        ): RenewalReason? = when {
            served == null -> RenewalReason.Missing
            served.validUntil <= deadline -> RenewalReason.Expiring
            !served.domains.containsAll(requiredDomains.map { it.lowercase() }) -> RenewalReason.DomainsMissing
            else -> null
        }
    }
}
