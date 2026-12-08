package app.werkbank.app.projects.item

import app.werkbank.app.dns.DnsRecordGenerator
import app.werkbank.database.DatabaseManager
import app.werkbank.database.Service
import app.werkbank.database.Services
import app.werkbank.plugins.auth.AUTH_USER_JWT
import io.ktor.server.auth.*
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import org.jetbrains.exposed.v1.core.eq
import org.koin.ktor.ext.inject

fun Route.deleteProject() {

    val db by inject<DatabaseManager>()
    val dnsRecordGenerator by inject<DnsRecordGenerator>()

    authenticate(AUTH_USER_JWT) {
        delete {
            val project = call.getProjectWithPrincipalAsOwner() ?: return@delete

            val (username, projectKey, serviceKeys) = db.query {
                Triple(
                    project.owner.username,
                    project.projectKey,
                    Service.find { Services.project eq project.id }.map { it.serviceKey },
                )
            }

            db.query {
                // Services, password links and tunnel requests are removed via ON DELETE CASCADE
                project.delete()
            }

            dnsRecordGenerator.deleteProjectRecords(username, projectKey, serviceKeys)

            call.respondText("Ok")
        }
    }
}
