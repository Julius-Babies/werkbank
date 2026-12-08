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
