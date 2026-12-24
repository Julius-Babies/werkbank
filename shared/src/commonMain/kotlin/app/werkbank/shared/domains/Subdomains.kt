package app.werkbank.shared.domains

import app.werkbank.shared.Werkbankfile

/** Stands for the project domain itself in [subdomains]. */
const val PROJECT_ROOT = ""

/**
 * The subdomains of the project this entry is served on, [PROJECT_ROOT] being the project domain
 * itself. They are independent of where the project is reachable: the same subdomain exists below the
 * local project domain and below the cloud domain of every user.
 *
 * No domains or a blank one mean the project domain, an explicit `null` means none at all. An entry may
 * also be written out in full, ending with [projectDomain].
 */
fun Werkbankfile.Http.subdomains(projectDomain: String): List<String> {
    val entries = domains ?: return emptyList()
    if (entries.isEmpty()) return listOf(PROJECT_ROOT)
    val root = projectDomain.lowercase()
    return entries
        .map { it.trim().lowercase() }
        .map { if (it == root) PROJECT_ROOT else it.removeSuffix(".$root") }
        .distinct()
}

/** Puts [subdomain] in front of [baseDomain]. */
fun withSubdomain(subdomain: String, baseDomain: String): String =
    if (subdomain == PROJECT_ROOT) baseDomain else "$subdomain.$baseDomain"

/**
 * The entries responsible for requests to [subdomain], in file order. The project domain falls back to
 * all entries, so a project that only configures subdomains stays reachable there.
 */
fun List<Werkbankfile.Http>.servedOn(subdomain: String, projectDomain: String): List<Werkbankfile.Http> {
    val matching = filter { subdomain.lowercase() in it.subdomains(projectDomain) }
    return if (subdomain == PROJECT_ROOT) matching + (this - matching.toSet()) else matching
}
