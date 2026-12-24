package app.werkbank.app.domains

/**
 * What a cloud domain addresses, from one of
 * - `<project>.<user>`
 * - `<service>-<project>.<user>`
 * - `<subdomain>.<project>.<user>`
 */
data class ProjectHost(
    val username: String,
    val projectKey: String,
    val serviceKey: String? = null,
    val subdomain: String? = null,
) {
    companion object {
        /** Parses [domain], a host without the domain suffix. Returns null if it has any other form. */
        fun parse(domain: String): ProjectHost? {
            val labels = domain.split(".")
            if (labels.any { it.isEmpty() }) return null
            return when (labels.size) {
                2 -> {
                    val (destination, username) = labels
                    if ('-' !in destination) return ProjectHost(username, projectKey = destination)
                    val (service, project) = destination.split('-', limit = 2)
                    ProjectHost(username, projectKey = project, serviceKey = service)
                }
                3 -> {
                    val (subdomain, project, username) = labels
                    ProjectHost(username, projectKey = project, subdomain = subdomain.lowercase())
                }
                else -> null
            }
        }
    }
}
