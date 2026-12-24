package commands.setup

import app.config.MainConfig
import app.data.Project
import app.dependencies.AppDependency
import app.dependencies.DependencyOrchestrator
import app.dependencies.docker.PortAlreadyInUseException
import app.dependencies.keycloak.Keycloak
import app.repository.ProjectRepository
import app.werkbank.shared.Werkbankfile
import app.werkbank.shared.domains.isDnsLabel
import app.werkbank.shared.setup.SetupResponse
import com.charleskorn.kaml.Yaml
import com.github.ajalt.clikt.command.SuspendingCliktCommand
import es.jvbabi.kfile.File
import http.httpClient
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.qualifier.named
import util.buildStyledString
import kotlin.system.exitProcess

class SetupCommand : SuspendingCliktCommand("setup"), KoinComponent {

    private val projectRepository by inject<ProjectRepository>()
    private val dependencies by inject<List<AppDependency>>(named("Dependencies"))
    private val orchestrator by inject<DependencyOrchestrator>()
    private val mainConfig by inject<MainConfig>()

    override val invokeWithoutSubcommand: Boolean = true
    override suspend fun run() {
        val currentDirectory = File.getWorkingDirectory()
        val werkbankfile = currentDirectory.resolve("Werkbankfile.yaml")

        if (!werkbankfile.exists()) {
            println(buildStyledString { red { +"No Werkbankfile found in current directory" } })
            return
        }

        val werkbankFileContent = werkbankfile.readText()
        val werkbankFile = Yaml.default.decodeFromString(Werkbankfile.serializer(), werkbankFileContent)

        if (!isDnsLabel(werkbankFile.project.id)) {
            println(buildStyledString { red { +"Invalid project id '${werkbankFile.project.id}' in Werkbankfile.yaml" } })
            println("The id is part of the project's domain: use 1 to 63 letters (a-z), digits or hyphens, without a hyphen at the start or end.")
            exitProcess(1)
        }

        // Read the raw config: getAllProjects() would drop a moved project before its states could be kept
        mainConfig.getConfig().projects.orEmpty().firstOrNull { it.id == werkbankFile.project.id }?.let { existingProject ->
            val wasMoved = !File(existingProject.path).resolve(ProjectRepository.WERKBANKFILE_NAME).exists()
            if (wasMoved) {
                println(buildStyledString { gray { +"Project with id ${werkbankFile.project.id} was moved from ${existingProject.path}" } })
            } else if (existingProject.path != currentDirectory.absolutePath) {
                println(buildStyledString { yellow { +"Project with id ${werkbankFile.project.id} already exists in another directory" } })
                println("By continuing, the path of the existing project will be overwritten. This can be useful if the project got moved.")
                println(buildStyledString {
                    +"Continue? "
                    gray { +"(y/n)" }
                })

                val response = readln()
                if (response.lowercase() != "y") return
            }
            println(buildStyledString { gray { +"Project with id ${werkbankFile.project.id} already exists, updating config" } })
        }

        projectRepository.importProject(Project(
            id = werkbankFile.project.id,
            name = werkbankFile.project.name,
            path = currentDirectory.absolutePath
        ))

        println(buildStyledString { green { +"Project ${werkbankFile.project.name} successfully imported" } })

        if (werkbankFile.dependencies?.keycloak == true) {
            val keycloak = dependencies.filterIsInstance<Keycloak>().firstOrNull()
                ?: error("Keycloak dependency not found")
            try {
                orchestrator.up(keycloak)
            } catch (e: PortAlreadyInUseException) {
                println(buildStyledString { red { +"Failed to boot Keycloak: Port ${e.port} is already in use by ${e.identifier}. Please stop the service using this port and try again." } })
                exitProcess(1)
            }
            keycloak.ensureRealm(
                projectId = werkbankFile.project.id,
                projectName = werkbankFile.project.name
            )
        }

        if (mainConfig.getConfig().auth != null && !werkbankFile.disallowCloud) {
            println(buildStyledString { gray { +"Uploading Werkbankfile" } })
            val client = httpClient()
            val response = client.post("https://${mainConfig.getConfig().werkbankCloudDomain}/api/projects") {
                contentType(ContentType.Application.Json)
                setBody(werkbankFile)
                bearerAuth(mainConfig.getConfig().auth!!.bearer)
            }
            if (!response.status.isSuccess()) {
                println(buildStyledString { red { +"Failed to upload Werkbankfile: ${response.bodyAsText()}" } })
                return
            }

            val data = response.body<SetupResponse>()
            mainConfig.updateConfig { config ->
                config.copy(
                    projects = config.projects?.map { project ->
                        if (project.id != werkbankFile.project.id) return@map project
                        return@map project.copy(
                            cloudId = data.projectId.toString()
                        )
                    }
                )
            }

            val icon = IconResolver.resolve(currentDirectory)
            if (icon != null) {
                println(buildStyledString { gray { +"Uploading icon from ${icon.sourcePath}" } })
                val uploadIconResult = client.post("https://${mainConfig.getConfig().werkbankCloudDomain}/api/projects/${data.projectId}/icon") {
                    bearerAuth(mainConfig.getConfig().auth!!.bearer)
                    setBody(icon.bytes)
                }

                if (!uploadIconResult.status.isSuccess()) {
                    println(buildStyledString { red { +"Failed to upload icon: ${uploadIconResult.bodyAsText()}" } })
                }
            }
        }
    }
}
