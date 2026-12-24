package app.werkbank.app.dns

import app.werkbank.app.certificates.UserCertificateGenerator

/**
 * Single source of truth for the A records of users, projects and services. Sign-up, project setup,
 * deletion and [app.werkbank.app.jobs.dns_sync.DnsSyncJob] all go through here, so the records
 * created on the spot and the ones the sync job enforces cannot drift apart.
 *
 * The wildcard records come from [UserCertificateGenerator], so they match the user's certificate.
 */
class DnsRecordGenerator(
    private val domainSuffix: String,
    private val dnsManager: DnsManager,
    private val userCertificateGenerator: UserCertificateGenerator,
) {

    fun userDomains(username: String): List<String> = userCertificateGenerator.userDomains(username)

    fun projectDomain(username: String, projectKey: String): String =
        "${projectKey.lowercase()}.${username.lowercase()}.$domainSuffix"

    /**
     * The domain of a project and the wildcard below it. The latter needs its own record: the project
     * record keeps the user's wildcard from applying to anything below the project domain.
     */
    fun projectDomains(username: String, projectKey: String): List<String> = listOfNotNull(
        projectDomain(username, projectKey),
        userCertificateGenerator.projectWildcard(username, projectKey),
    )

    fun serviceDomain(username: String, projectKey: String, serviceKey: String): String =
        "$serviceKey-${projectKey.lowercase()}.${username.lowercase()}.$domainSuffix"

    suspend fun createUserRecords(username: String) = userDomains(username).forEach { dnsManager.createRecord(it) }

    suspend fun createProjectRecords(username: String, projectKey: String) =
        projectDomains(username, projectKey).forEach { dnsManager.createRecord(it) }

    suspend fun createServiceRecord(username: String, projectKey: String, serviceKey: String) =
        dnsManager.createRecord(serviceDomain(username, projectKey, serviceKey))

    suspend fun deleteServiceRecord(username: String, projectKey: String, serviceKey: String) =
        dnsManager.deleteRecord(serviceDomain(username, projectKey, serviceKey))

    /** Deletes the project records and the records of the given [serviceKeys]. */
    suspend fun deleteProjectRecords(username: String, projectKey: String, serviceKeys: List<String>) {
        projectDomains(username, projectKey).forEach { dnsManager.deleteRecord(it) }
        serviceKeys.forEach { deleteServiceRecord(username, projectKey, it) }
    }

    /** Every record that has to exist for the given users, projects and services. */
    fun requiredDomains(
        usernames: List<String>,
        projects: List<ProjectRef>,
        services: List<ServiceRef>,
    ): Set<String> = buildSet {
        usernames.forEach { addAll(userDomains(it)) }
        projects.forEach { addAll(projectDomains(it.username, it.projectKey)) }
        services.forEach { add(serviceDomain(it.username, it.projectKey, it.serviceKey)) }
    }

    data class ProjectRef(val username: String, val projectKey: String)
    data class ServiceRef(val username: String, val projectKey: String, val serviceKey: String)
}
