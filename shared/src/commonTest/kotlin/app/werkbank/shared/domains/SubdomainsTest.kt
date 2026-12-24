package app.werkbank.shared.domains

import app.werkbank.shared.Werkbankfile.Http
import kotlin.test.Test
import kotlin.test.assertEquals

class SubdomainsTest {

    private val projectDomain = "shop.wb.local"

    private fun subdomains(domains: List<String>?) =
        Http(domains = domains, targetService = "api").subdomains(projectDomain)

    @Test
    fun missingOrBlankDomainsMeanTheProjectDomain() {
        assertEquals(listOf(PROJECT_ROOT), Http(targetService = "api").subdomains(projectDomain))
        assertEquals(listOf(PROJECT_ROOT), subdomains(listOf(" ")))
        assertEquals(listOf(PROJECT_ROOT), subdomains(listOf("shop.wb.local")))
    }

    @Test
    fun nullDisablesTheIncludedDomains() {
        assertEquals(emptyList(), subdomains(null))
    }

    @Test
    fun shortAndFullNotationAreTheSame() {
        assertEquals(listOf("api-service"), subdomains(listOf("api-service", "API-Service.shop.wb.local")))
    }

    @Test
    fun prependsTheSubdomainOnce() {
        assertEquals("api.shop.wb.local", withSubdomain("api", projectDomain))
        assertEquals("shop.wb.local", withSubdomain(PROJECT_ROOT, projectDomain))
    }

    @Test
    fun selectsEntriesBySubdomain() {
        val api = Http(domains = listOf("api"), targetService = "api")
        val ui = Http(targetService = "ui")
        val entries = listOf(api, ui)

        assertEquals(listOf(api), entries.servedOn("API", projectDomain))
        assertEquals(emptyList(), entries.servedOn("unknown", projectDomain))
        assertEquals(listOf(ui, api), entries.servedOn(PROJECT_ROOT, projectDomain))
    }
}
