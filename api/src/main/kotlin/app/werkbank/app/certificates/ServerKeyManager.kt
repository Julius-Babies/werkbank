package app.werkbank.app.certificates

import app.werkbank.app.domains.stripRemoteLabel
import app.werkbank.config.AppConfig
import app.werkbank.database.Certificate
import app.werkbank.database.Certificates
import app.werkbank.database.DatabaseManager
import app.werkbank.database.User
import app.werkbank.database.Users
import io.ktor.util.logging.KtorSimpleLogger
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lowerCase
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.ByteArrayInputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

class ServerKeyManager : X509ExtendedKeyManager(), KoinComponent {

    private val db by inject<DatabaseManager>()
    private val appConfig by inject<AppConfig>()
    private val cache = ConcurrentHashMap<String, CertKeyPair>()
    private val logger = KtorSimpleLogger("ServerKeyManager")

    private data class CertKeyPair(
        val certs: List<X509Certificate>,
        val key: PrivateKey,
        val validUntil: Instant,
    )

    /** Drops the cached certificate of [username], e.g. after a renewal stored a new one. */
    fun invalidateForUser(username: String) {
        cache.remove(username.lowercase())?.let { logger.trace("invalidate: dropped cert for $username") }
    }

    override fun getClientAliases(
        keyType: String?,
        issuers: Array<out Principal?>?
    ): Array<out String?>? {
        error("Not supported")
    }

    override fun chooseClientAlias(
        keyType: Array<out String?>?,
        issuers: Array<out Principal?>?,
        socket: Socket?
    ): String? {
        error("Not supported")
    }

    override fun getServerAliases(
        keyType: String?,
        issuers: Array<out Principal?>?
    ): Array<out String?>? {
        error("Not supported")
    }

    override fun chooseServerAlias(
        keyType: String?,
        issuers: Array<out Principal?>?,
        socket: Socket?
    ): String? {
        error("Not supported")
    }

    override fun getCertificateChain(alias: String?): Array<out X509Certificate?>? {
        val username = alias ?: return null
        return resolve(username)?.certs?.toTypedArray()
    }

    override fun getPrivateKey(alias: String?): PrivateKey? {
        val username = alias ?: return null
        return resolve(username)?.key
    }

    override fun chooseEngineServerAlias(
        keyType: String?,
        issuers: Array<out Principal?>?,
        engine: SSLEngine?
    ): String? {
        val session = engine?.handshakeSession as? ExtendedSSLSession ?: return null

        val sniName = session.requestedServerNames
            .filterIsInstance<SNIHostName>()
            .firstOrNull()
            ?.asciiName
            ?: return null

        val suffix = ".${appConfig.domainSuffix}"
        if (!sniName.endsWith(suffix)) return null

        return stripRemoteLabel(sniName, appConfig.domainSuffix).removeSuffix(suffix).split(".").lastOrNull()
    }

    private fun resolve(username: String): CertKeyPair? {
        val key = username.lowercase()
        cache[key]?.let { if (it.validUntil > Clock.System.now()) return it else cache.remove(key) }

        logger.trace("resolve: looking up $username")
        val pair = try {
            db.queryBlocking {
                val user = User.find { Users.username.lowerCase() eq username.lowercase() }
                    .firstOrNull()
                if (user == null) {
                    logger.warn("resolve: user $username not found in DB")
                    return@queryBlocking null
                }
                logger.trace("resolve: found user {}", user.id)

                // Longest remaining validity wins; a record counts as valid from creation until validUntil.
                val certRecord = Certificate.find {
                    (Certificates.user eq user.id) and (Certificates.validUntil greater Clock.System.now())
                }.orderBy(Certificates.validUntil to SortOrder.DESC).firstOrNull()
                if (certRecord == null) {
                    logger.warn("resolve: no valid certificate found for user $username")
                    return@queryBlocking null
                }
                logger.trace("resolve: found cert record {}", certRecord.id)

                val certs = parseCertificateChain(certRecord.certificate.bytes)
                if (certs.isEmpty()) {
                    logger.warn("resolve: failed to parse certificate for $username")
                    return@queryBlocking null
                }

                val privateKey = parsePrivateKey(certRecord.privateKey.bytes)
                if (privateKey == null) {
                    logger.warn("resolve: failed to parse private key for $username")
                    return@queryBlocking null
                }

                CertKeyPair(certs, privateKey, certRecord.validUntil)
            }
        } catch (e: Exception) {
            logger.error("resolve: exception for $username: ${e.message}")
            null
        }

        if (pair != null) {
            logger.trace("resolve: cached cert+key for $username")
            cache[key] = pair
        }
        return pair
    }

    private fun parseCertificateChain(pemBytes: ByteArray): List<X509Certificate> = try {
        @Suppress("UNCHECKED_CAST")
        CertificateFactory.getInstance("X.509")
            .generateCertificates(ByteArrayInputStream(pemBytes)) as List<X509Certificate>
    } catch (_: Exception) {
        emptyList()
    }

    private fun parsePrivateKey(pemBytes: ByteArray): PrivateKey? = try {
        val pem = pemBytes.decodeToString()
        val base64 = pem.lineSequence().filter { !it.startsWith("-----") }.joinToString("")
        val encoded = Base64.getDecoder().decode(base64)
        val spec = PKCS8EncodedKeySpec(encoded)

        try {
            KeyFactory.getInstance("RSA").generatePrivate(spec)
        } catch (_: Exception) {
            KeyFactory.getInstance("EC").generatePrivate(spec)
        }
    } catch (_: Exception) {
        null
    }
}