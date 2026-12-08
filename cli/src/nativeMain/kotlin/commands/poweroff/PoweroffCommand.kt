package commands.poweroff

import app.dependencies.DependencyOrchestrator
import com.github.ajalt.clikt.command.SuspendingCliktCommand
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class PoweroffCommand: SuspendingCliktCommand("poweroff"), KoinComponent {
    private val orchestrator by inject<DependencyOrchestrator>()

    private val all by option("--all", help = "Also stops the reverse proxy, so cloud domains of local projects stop resolving")
        .flag()

    override suspend fun run() {
        orchestrator.poweroff(all)
    }
}
