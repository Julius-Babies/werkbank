package app.werkbank.app.dns

/**
 * Single source of truth for the A records of users, projects and services. Sign-up, project setup,
 * deletion and [app.werkbank.app.jobs.dns_sync.DnsSyncJob] all go through here, so the records
 * created on the spot and the ones the sync job enforces cannot drift apart.
 */
class DnsRecordGenerator(
    private val domainSuffix: String,
    private val dnsManager: DnsManager,
) {

    fun userDomains(username: String): List<String> {
        val user = username.lowercase()
        return listOf("*.$user.$domainSuffix", "*.$user.external-user.$domainSuffix")
    }

    fun projectDomain(username: String, projectKey: String): String =
        "${projectKey.lowercase()}.${username.lowercase()}.$domainSuffix"

    fun serviceDomain(username: String, projectKey: String, serviceKey: String): String =
        "$serviceKey-${projectKey.lowercase()}.${username.lowercase()}.$domainSuffix"

    suspend fun createUserRecords(username: String) = userDomains(username).forEach { dnsManager.createRecord(it) }

    suspend fun createProjectRecord(username: String, projectKey: String) =
        dnsManager.createRecord(projectDomain(username, projectKey))

    suspend fun createServiceRecord(username: String, projectKey: String, serviceKey: String) =
        dnsManager.createRecord(serviceDomain(username, projectKey, serviceKey))

    suspend fun deleteServiceRecord(username: String, projectKey: String, serviceKey: String) =
        dnsManager.deleteRecord(serviceDomain(username, projectKey, serviceKey))

    /** Deletes the project record and the records of the given [serviceKeys]. */
    suspend fun deleteProjectRecords(username: String, projectKey: String, serviceKeys: List<String>) {
        dnsManager.deleteRecord(projectDomain(username, projectKey))
        serviceKeys.forEach { deleteServiceRecord(username, projectKey, it) }
    }

    /** Every record that has to exist for the given users, projects and services. */
    fun requiredDomains(
        usernames: List<String>,
        projects: List<ProjectRef>,
        services: List<ServiceRef>,
    ): Set<String> = buildSet {
        usernames.forEach { addAll(userDomains(it)) }
        projects.forEach { add(projectDomain(it.username, it.projectKey)) }
        services.forEach { add(serviceDomain(it.username, it.projectKey, it.serviceKey)) }
    }

    data class ProjectRef(val username: String, val projectKey: String)
    data class ServiceRef(val username: String, val projectKey: String, val serviceKey: String)
}
