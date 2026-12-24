package app.werkbank.shared.domains

private val DNS_LABEL = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?", RegexOption.IGNORE_CASE)

/** Whether [value] can be used as a single label of a domain, as project ids are. */
fun isDnsLabel(value: String): Boolean = DNS_LABEL.matches(value)
