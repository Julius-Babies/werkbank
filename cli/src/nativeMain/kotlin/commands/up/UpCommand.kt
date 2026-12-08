package commands.up

import app.data.ProjectServicesNotConfiguredException
import app.dependencies.DependencyOrchestrator
import app.dependencies.docker.PortAlreadyInUseException
import app.repository.ProjectRepository
import com.charleskorn.kaml.Yaml
import com.github.ajalt.clikt.command.SuspendingCliktCommand
import com.github.ajalt.clikt.parameters.options.flag
import app.werkbank.shared.Werkbankfile
import com.github.ajalt.clikt.parameters.options.option
import es.jvbabi.kfile.File
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import util.buildStyledString
import kotlin.system.exitProcess

class UpCommand: SuspendingCliktCommand("up"), KoinComponent {
    private val projectRepository by inject<ProjectRepository>()
    private val orchestrator by inject<DependencyOrchestrator>()

    val startInfrastructure by option("--start-infrastructure", help = "Starts the infrastructure")
        .flag()

    override suspend fun run() {
        var currentDirectory = File.getWorkingDirectory()
        var werkbankfile = currentDirectory.resolve("Werkbankfile.yaml")

        while (currentDirectory.parent != null && !werkbankfile.exists()) {
            currentDirectory = currentDirectory.parent!!
            werkbankfile = currentDirectory.resolve("Werkbankfile.yaml")
        }

        if (startInfrastructure) {
            println(buildStyledString { green { +"Starting core infrastructure" } })
            orchestrator.up(project = null)
        }

        if (!werkbankfile.exists()) {
            if (!startInfrastructure) println(buildStyledString { red { +"No Werkbankfile found in current directory or any parent directory" } })
            return
        }

        val werkbankFileContent = werkbankfile.readText()
        val werkbankFile = Yaml.default.decodeFromString(Werkbankfile.serializer(), werkbankFileContent)
        val projectId = werkbankFile.project.id
        val project = projectRepository.getAllProjects().firstOrNull { it.id == projectId } ?: error("Project with id $projectId not found")

        // Full infrastructure already covers this project's dependencies.
        if (!startInfrastructure) try {
            orchestrator.up(project)
        } catch (e: PortAlreadyInUseException) {
            println(buildStyledString { red { +"Port ${e.port} is already in use by ${e.identifier}. Please stop the service using this port and try again." } })
            exitProcess(1)
        }

        try {
            project.start()
            orchestrator.markRunning(project)
        } catch (e: ProjectServicesNotConfiguredException) {
            println(buildStyledString { red { +"Services ${e.serviceNames.joinToString(", ")} are not configured. Run \"wb setup\" to apply the changes of the Werkbankfile." } })
        } catch (e: PortAlreadyInUseException) {
            println(buildStyledString { red { +"Port ${e.port} is already in use by ${e.identifier}. Please stop the service using this port and try again." } })
            exitProcess(1)
        }
    }
}