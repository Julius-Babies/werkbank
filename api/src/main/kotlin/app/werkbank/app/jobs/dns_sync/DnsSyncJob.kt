package app.werkbank.app.jobs.dns_sync

import app.werkbank.app.dns.DnsManager
import app.werkbank.app.jobs.PeriodicJob
import app.werkbank.config.AppConfig
import app.werkbank.database.DatabaseManager
import app.werkbank.database.Projects
import app.werkbank.database.Services
import app.werkbank.database.Users
import io.opentelemetry.kotlin.tracing.Span
import org.jetbrains.exposed.v1.jdbc.select
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes

/**
 * Reconciles the DNS records with the database: every user, project and service gets the A record
 * it would have received on creation. Repairs records lost to a failed request, a changed target IP
 * or manual edits in the DNS provider.
 */
class DnsSyncJob : PeriodicJob(
    name = "dns-sync",
    interval = 5.minutes,
), KoinComponent {

    private val db by inject<DatabaseManager>()
    private val dnsManager by inject<DnsManager>()
    private val appConfig by inject<AppConfig>()
    private val logger = LoggerFactory.getLogger(DnsSyncJob::class.java)

    override suspend fun execute(span: Span) {
        val domains = requiredDomains()
        span.setLongAttribute("dns.records.required", domains.size.toLong())

        val changed = dnsManager.ensureRecords(domains)
        span.setLongAttribute("dns.records.changed", changed.size.toLong())
        if (changed.isNotEmpty()) logger.info("Created or updated {} DNS record(s): {}", changed.size, changed)
    }

    private suspend fun requiredDomains(): Set<String> = db.query {
        val users = Users
            .select(Users.username)
            .map { it[Users.username] }

        val projects = (Projects innerJoin Users)
            .select(Projects.projectKey, Users.username)
            .map { ProjectRef(it[Users.username], it[Projects.projectKey]) }

        val services = (Services innerJoin Projects innerJoin Users)
            .select(Services.serviceKey, Projects.projectKey, Users.username)
            .map { ServiceRef(it[Users.username], it[Projects.projectKey], it[Services.serviceKey]) }

        requiredDomains(appConfig.domainSuffix, users, projects, services)
    }

    data class ProjectRef(val username: String, val projectKey: String)
    data class ServiceRef(val username: String, val projectKey: String, val serviceKey: String)

    companion object {
        /** Mirrors the records created on sign-up, project setup and service creation. */
        fun requiredDomains(
            domainSuffix: String,
            usernames: List<String>,
            projects: List<ProjectRef>,
            services: List<ServiceRef>,
        ): Set<String> = buildSet {
            usernames.forEach { add("*.${it.lowercase()}.$domainSuffix") }
            projects.forEach { add("${it.projectKey.lowercase()}.${it.username.lowercase()}.$domainSuffix") }
            services.forEach {
                add("${it.serviceKey}-${it.projectKey.lowercase()}.${it.username.lowercase()}.$domainSuffix")
            }
        }
    }
}
