package app.werkbank.app.dns

interface DnsManager {

    /**
     * Creates a new A record for the given domain.
     */
    suspend fun createRecord(domain: String)
    suspend fun deleteRecord(domain: String)

    /**
     * Makes sure an A record pointing to the configured target exists for every domain, creating or
     * updating the ones that are missing or stale. Records not in [domains] are left untouched.
     *
     * @return the domains that were created or updated
     */
    suspend fun ensureRecords(domains: Collection<String>): List<String>

    /**
     * Creates a new TXT record for the given domain.
     */
    suspend fun createTxtRecord(domain: String, content: String)
    suspend fun deleteTxtRecord(domain: String)
}
