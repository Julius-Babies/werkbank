package app.dependencies.reverse_proxy

import app.config.DEFAULT_BASE_DOMAIN
import app.config.MainConfig
import app.config.WerkbankConfig
import app.dependencies.AppDependency
import app.dependencies.ReverseProxyRecord
import app.dependencies.reverse_proxy.ReverseProxyConfiguration.Group
import app.dependencies.reverse_proxy.ReverseProxyConfiguration.HostMatch
import app.dependencies.reverse_proxy.ReverseProxyConfiguration.Route
import app.dependencies.reverse_proxy.ReverseProxyConfiguration.Target
import app.repository.ProjectRepository
import app.runtime.RunningProjects
import app.storage.isDevMode
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.qualifier.named
import app.werkbank.shared.Werkbankfile
import app.werkbank.shared.domains.PROJECT_ROOT
import app.werkbank.shared.domains.REMOTE_LABEL
import app.werkbank.shared.domains.isDnsLabel
import app.werkbank.shared.domains.subdomains
import app.werkbank.shared.domains.withSubdomain
import util.buildStyledString

/**
 * Builds the provider-neutral [ReverseProxyConfiguration] from the current project
 * and dependency state. The result is consumed by any [ReverseProxy] implementation,
 * so no Traefik (or other provider) specifics may leak in here.
 */
class ReverseProxyConfigurationResolver : KoinComponent {
    private val projectRepository by inject<ProjectRepository>()
    private val mainConfig by inject<MainConfig>()
    private val dependencies by inject<List<AppDependency>>(named("Dependencies"))
    private val runningProjects by inject<RunningProjects>()

    fun resolve(): ReverseProxyConfiguration {
        val internalRecords = dependencies.flatMap { dependency ->
            dependency.reverseProxyRecords.map { record -> dependency.key to record }
        }
        val remoteFallbacks = resolveRemoteFallbackGroups()
        val groups = resolveProjectGroups() +
            remoteFallbacks +
            internalRecords.map { (key, record) -> internalGroup(key, record) }
        val cloudHosts = remoteFallbacks.flatMap { group -> group.routes.flatMap { it.hosts } }
            .filterIsInstance<HostMatch.Exact>()
            .map { it.domain }
        val managedHosts = (internalRecords.map { (_, record) -> record.domain } + cloudHosts).distinct()
        return ReverseProxyConfiguration(groups = groups, managedHosts = managedHosts)
    }

    /**
     * One lowest-priority route per cloud domain of a local project (its base domain, one per service
     * and one per subdomain), forwarding to the cloud proxy through the remote variant of the domain. While the
     * project is up its local route wins; once it is down (or another device tunnels it) the request
     * still reaches the project via the cloud.
     */
    private fun resolveRemoteFallbackGroups(): List<Group> {
        val username = mainConfig.getConfig().auth?.username ?: return emptyList()
        return projectRepository.getAllProjects()
            .map { it.getConfig() }
            .filterNot { it.disallowCloud || it.http.isEmpty() }
            .flatMap { project ->
                val projectId = project.project.id.lowercase()
                val serviceNames = project.http.map { it.targetService.lowercase() }.distinct()
                val destinations = listOf("$projectId-remote" to projectId) +
                    serviceNames.map { serviceName -> "$projectId-$serviceName-remote" to "$serviceName-$projectId" }
                val groups = destinations.map { (name, destination) ->
                    Group(
                        name = name,
                        target = Target.Remote("https://${cloudDomain(destination, username, remote = true)}"),
                        routes = listOf(
                            Route(
                                hosts = listOf(HostMatch.Exact(cloudDomain(destination, username, remote = false))),
                                priority = REMOTE_FALLBACK_PRIORITY,
                            )
                        ),
                        descriptions = listOf(REMOTE_FALLBACK_DESCRIPTION),
                    )
                }
                groups + listOfNotNull(subdomainFallbackGroup(project, username))
            }
    }

    /**
     * Subdomains have no remote variant of their own, as it would need another wildcard per project on
     * the certificate. They connect to the one of the project and keep their host, which is what the
     * cloud proxy resolves the request by.
     */
    private fun subdomainFallbackGroup(project: Werkbankfile, username: String): Group? {
        val projectId = project.project.id.lowercase()
        val hosts = project.http
            .flatMap { cloudSubdomains(it, "$projectId.$DEFAULT_BASE_DOMAIN") }
            .filterNot { it == PROJECT_ROOT }
            .distinct()
            .map { HostMatch.Exact(withSubdomain(it, cloudDomain(projectId, username, remote = false))) }
        if (hosts.isEmpty()) return null
        return Group(
            name = "$projectId-remote-subdomains",
            target = Target.Remote("https://${cloudDomain(projectId, username, remote = true)}", keepHost = true),
            routes = listOf(Route(hosts = hosts, priority = REMOTE_FALLBACK_PRIORITY)),
            descriptions = listOf(REMOTE_FALLBACK_DESCRIPTION),
        )
    }

    /** The cloud certificate and DNS records only cover a single label below the project domain. */
    private fun cloudSubdomains(httpEntry: Werkbankfile.Http, mainDomain: String): List<String> =
        httpEntry.subdomains(mainDomain).filter { it == PROJECT_ROOT || isDnsLabel(it) }

    /** `<destination>.<user>[.remote].<cloud>`, where the destination is `<project>` or `<service>-<project>`. */
    private fun cloudDomain(destination: String, username: String, remote: Boolean): String =
        buildString {
            append("${destination.lowercase()}.${username.lowercase()}.")
            if (remote) append("$REMOTE_LABEL.")
            append(mainConfig.getConfig().werkbankCloudDomain)
        }

    /** One group per exposed project service, mirroring the project's `http` entries. */
    private fun resolveProjectGroups(): List<Group> {
        val projects = projectRepository.getAllProjects().associate { it.getWerkbankConfig() to it.getConfig() }
        return projects.flatMap { (state, project) ->
            val mainDomain = "${project.project.id.lowercase()}.$DEFAULT_BASE_DOMAIN"
            val projectBaseDomains = listOfNotNull(mainDomain, project.project.externalDomain)

            project.http.groupBy { it.targetService }.mapNotNull { (targetServiceName, httpEntries) ->
                val targetService = project.services.firstOrNull { it.name == targetServiceName }
                if (targetService == null) {
                    println(buildStyledString { red { +"HTTP entry references unknown service '$targetServiceName' in project '${project.project.name}'" } })
                    return@mapNotNull null
                }
                val serviceState = state.services.firstOrNull { it.name == targetServiceName }?.serviceState
                if (serviceState == null || serviceState == WerkbankConfig.Project.Service.ServiceState.Disabled) return@mapNotNull null

                val serviceName = project.project.id.lowercase() + "-" + targetServiceName.lowercase()

                val target = when (serviceState) {
                    WerkbankConfig.Project.Service.ServiceState.Docker -> {
                        val dockerMode = targetService.modes.docker ?: error("Service $targetServiceName has no docker mode")
                        val containerName = "werkbank${if (isDevMode) "-dev" else ""}-${project.project.id.lowercase()}-${dockerMode.container}"
                        Target.DockerContainer(hostname = containerName, port = dockerMode.port)
                    }
                    WerkbankConfig.Project.Service.ServiceState.Local -> {
                        val localMode = targetService.modes.local ?: error("Service $targetServiceName has no local mode")
                        Target.Host(port = localMode.port)
                    }
                    WerkbankConfig.Project.Service.ServiceState.Disabled -> return@mapNotNull null
                }

                val descriptions = mutableListOf<String>()
                val routes = httpEntries.map { httpEntry ->
                    val subdomains = httpEntry.subdomains(mainDomain)
                    val werkbankDomains = subdomains.flatMap { subdomain ->
                        projectBaseDomains.map { baseDomain -> withSubdomain(subdomain, baseDomain) }
                    }
                    val externalDomains = httpEntry.externalDomains
                        .filterNot { it.isBlank() }
                        .map { it.toHostMatch() }
                    // Only while the project is up; otherwise the remote fallback serves the domain.
                    val cloudDomains = mainConfig.getConfig().auth?.username?.let { username ->
                        if (project.disallowCloud || !runningProjects.isRunning(project.project.id)) return@let emptyList()
                        val projectId = project.project.id.lowercase()
                        val serviceDomain = cloudDomain("${targetServiceName.lowercase()}-$projectId", username, remote = false)
                        val projectDomain = cloudDomain(projectId, username, remote = false)
                        val projectDomains = cloudSubdomains(httpEntry, mainDomain).map { withSubdomain(it, projectDomain) }
                        (listOf(serviceDomain) + projectDomains).map { HostMatch.Exact(it) }
                    } ?: emptyList()
                    httpEntry.description?.let { descriptions.add(it) }

                    Route(
                        hosts = werkbankDomains.map { HostMatch.Exact(it) } + externalDomains + cloudDomains,
                        pathPrefixes = httpEntry.pathPrefixes.ifEmpty { listOf("/") },
                        priority = httpEntry.priority,
                    )
                }

                Group(name = serviceName, target = target, routes = routes, descriptions = descriptions)
            }
        }
    }

    /** One group per internal dependency endpoint (e.g. the Keycloak or Jaeger UI). */
    private fun internalGroup(dependencyKey: String, record: ReverseProxyRecord): Group = Group(
        name = "${dependencyKey}-${record.domain.replace(".", "-")}",
        target = Target.DockerContainer(hostname = record.containerName, port = record.port),
        routes = listOf(Route(hosts = listOf(HostMatch.Exact(record.domain)))),
    )

    private fun String.toHostMatch(): HostMatch = when {
        startsWith("**.") -> HostMatch.DeepWildcard(removePrefix("**."))
        startsWith("*.") -> HostMatch.SubdomainWildcard(removePrefix("*."))
        else -> HostMatch.Exact(this)
    }

    private companion object {
        /** Below any local route, whose default priority is the length of its rule. */
        const val REMOTE_FALLBACK_PRIORITY = 1

        const val REMOTE_FALLBACK_DESCRIPTION = "Forwards to the werkbank cloud while the project is not up on this machine"
    }
}
