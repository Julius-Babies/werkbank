package app.werkbank.app.jobs.dns_sync

import app.werkbank.app.dns.DnsManager
import app.werkbank.app.dns.DnsRecordGenerator
import app.werkbank.app.dns.DnsRecordGenerator.ProjectRef
import app.werkbank.app.dns.DnsRecordGenerator.ServiceRef
import app.werkbank.app.jobs.PeriodicJob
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
 * Reconciles the DNS records with the database: every user, project and service gets the A records
 * [DnsRecordGenerator] derives for it. Repairs records lost to a failed request, a changed target IP
 * or manual edits in the DNS provider.
 */
class DnsSyncJob : PeriodicJob(
    name = "dns-sync",
    interval = 5.minutes,
), KoinComponent {

    private val db by inject<DatabaseManager>()
    private val dnsManager by inject<DnsManager>()
    private val dnsRecordGenerator by inject<DnsRecordGenerator>()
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

        dnsRecordGenerator.requiredDomains(users, projects, services)
    }
}
