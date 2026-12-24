package app.werkbank.app.projects.create

import app.werkbank.app.certificates.UserCertificateGenerator
import app.werkbank.app.dns.DnsRecordGenerator
import app.werkbank.app.tools.icon_generator.IconGenerator
import app.werkbank.database.DatabaseManager
import app.werkbank.database.Project
import app.werkbank.database.Projects
import app.werkbank.database.Service
import app.werkbank.database.Services
import app.werkbank.plugins.auth.AUTH_USER_JWT
import app.werkbank.plugins.auth.UserPrincipal
import app.werkbank.shared.Werkbankfile
import app.werkbank.shared.setup.SetupResponse
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import org.koin.ktor.ext.inject

fun Route.createProject() {

    val db by inject<DatabaseManager>()
    val dnsRecordGenerator by inject<DnsRecordGenerator>()
    val userCertificateGenerator by inject<UserCertificateGenerator>()

    authenticate(AUTH_USER_JWT) {
        post {
            val principal = call.principal<UserPrincipal>()!!
            val username = principal.user.username
            val werkbankFile = call.receive<Werkbankfile>()
            if (werkbankFile.disallowCloud) return@post
            println(principal.user.username)
            println(werkbankFile)

            val project: Project

            val existingProject = db.query {
                Project
                    .find { (Projects.projectKey eq werkbankFile.project.id) and (Projects.owner eq principal.user.id.value) }
                    .firstOrNull()
            }

            if (existingProject == null) {
                project = db.query {
                    Project.new {
                        this.projectKey = werkbankFile.project.id
                        this.name = werkbankFile.project.name
                        this.owner = principal.user
                        this.icon = ExposedBlob(IconGenerator().generateRandomIcon())
                        this.accessState = Project.AccessState.Disabled
                    }
                }

                // Before the DNS calls, so a failing provider does not delay the certificate.
                if (userCertificateGenerator.projectWildcard(username, project.projectKey) != null) {
                    val projectKeys = db.query {
                        Project.find { Projects.owner eq principal.user.id.value }.map { it.projectKey }
                    }
                    userCertificateGenerator.request(principal.user, projectKeys)
                }

                dnsRecordGenerator.createProjectRecords(username, werkbankFile.project.id)

            } else {
                db.query {
                    existingProject.name = werkbankFile.project.name
                }

                project = existingProject
            }

            db.query {
                val servicesToDelete = Service.find { (Services.project eq project.id) and (Services.serviceKey notInList werkbankFile.services.map { it.name }) }
                servicesToDelete.forEach { serviceToDelete ->
                    serviceToDelete.delete()
                    dnsRecordGenerator.deleteServiceRecord(username, project.projectKey, serviceToDelete.serviceKey)
                }
            }

            werkbankFile.services.forEach { service ->
                db.query {
                    val existingService = Service.find { (Services.project eq project.id) and (Services.serviceKey eq service.name) }.firstOrNull()
                    if (existingService == null) {
                        Service.new {
                            this.project = project
                            this.serviceKey = service.name
                        }
                        dnsRecordGenerator.createServiceRecord(username, project.projectKey, service.name)
                    }
                }
            }

            call.respond(SetupResponse(
                projectId = project.id.value,
            ))
        }
    }
}
