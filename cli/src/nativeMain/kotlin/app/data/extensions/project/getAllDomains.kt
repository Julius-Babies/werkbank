package app.data.extensions.project

import app.data.Project
import app.werkbank.shared.domains.subdomains
import app.werkbank.shared.domains.withSubdomain

/** The main domain of the project, followed by the subdomains configured in the Werkbankfile. */
fun Project.getAllDomains(): List<String> =
    (listOf(mainDomain) + getConfig().http
        .flatMap { it.subdomains(mainDomain) }
        .map { withSubdomain(it, mainDomain) })
        .distinct()
