package app.werkbank.app.domains

/** Label that marks the remote variant of a user domain: `<destination>.<user>.remote.<suffix>`. */
const val REMOTE_LABEL = "remote"

/**
 * Maps a remote host to its regular counterpart (`x.alice.remote.<suffix>` → `x.alice.<suffix>`), so
 * everything that derives the user, project or service from the host treats both alike. Any other
 * host is returned unchanged.
 */
fun stripRemoteLabel(host: String, domainSuffix: String): String {
    val suffix = ".$domainSuffix"
    if (!host.endsWith(suffix, ignoreCase = true)) return host

    val labels = host.dropLast(suffix.length).split(".")
    if (labels.size != 3 || !labels.last().equals(REMOTE_LABEL, ignoreCase = true)) return host

    return "${labels[0]}.${labels[1]}$suffix"
}

private val HOST_HEADERS = setOf("host", "x-forwarded-host")

/**
 * Applies [stripRemoteLabel] to the host headers (port kept), so a service behind the tunnel sees a
 * remote request exactly like one to the regular domain and builds its URLs for that domain.
 */
fun stripRemoteLabelFromHeaders(
    headers: Map<String, List<String>>,
    domainSuffix: String,
): Map<String, List<String>> = headers.mapValues { (name, values) ->
    if (name.lowercase() !in HOST_HEADERS) return@mapValues values
    values.map { value ->
        val host = value.substringBefore(':')
        val port = value.substringAfter(':', missingDelimiterValue = "")
        val stripped = stripRemoteLabel(host, domainSuffix)
        if (port.isEmpty()) stripped else "$stripped:$port"
    }
}
