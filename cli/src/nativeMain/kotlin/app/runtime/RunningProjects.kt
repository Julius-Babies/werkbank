package app.runtime

import app.storage.storageRoot
import com.charleskorn.kaml.Yaml
import com.kgit2.kommand.process.Command
import com.kgit2.kommand.process.Stdio
import es.jvbabi.kfile.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Which projects are currently up (`wb up`), as opposed to merely configured. Only running projects
 * get local routes for their cloud domains; everything else falls back to the remote cloud proxy.
 *
 * The state is bound to the current boot: after a restart of the host nothing is running anymore,
 * so every project counts as down until it is brought up again.
 */
class RunningProjects {
    private val file = storageRoot.resolve("runtime.yaml")

    fun isRunning(projectId: String): Boolean = projectId in read().runningProjects

    fun markRunning(projectId: String) = update { it + projectId }

    fun markStopped(projectId: String) = update { it - projectId }

    fun markAllStopped() = update { emptySet() }

    private fun update(block: (Set<String>) -> Set<String>) {
        val state = RuntimeState(bootId = currentBootId(), runningProjects = block(read().runningProjects))
        file.writeText(Yaml.default.encodeToString(RuntimeState.serializer(), state))
    }

    private fun read(): RuntimeState {
        if (!file.exists()) return RuntimeState()
        val state = runCatching { Yaml.default.decodeFromString(RuntimeState.serializer(), file.readText()) }
            .getOrNull() ?: return RuntimeState()
        return if (state.bootId != null && state.bootId == currentBootId()) state else RuntimeState()
    }

    @Serializable
    private data class RuntimeState(
        @SerialName("boot_id") val bootId: String? = null,
        @SerialName("running_projects") val runningProjects: Set<String> = emptySet(),
    )

    private companion object {
        /** Identifies the current boot; changes with every restart of the host. */
        fun currentBootId(): String? {
            val linuxBootId = File("/proc/sys/kernel/random/boot_id")
            if (linuxBootId.exists()) return linuxBootId.readText().trim()

            // macOS: the boot time is stable for the whole uptime and changes on restart.
            return runCatching {
                Command("sysctl")
                    .args(listOf("-n", "kern.boottime"))
                    .stdout(Stdio.Pipe)
                    .stderr(Stdio.Null)
                    .spawn()
                    .waitWithOutput()
                    .stdout
                    ?.trim()
            }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
    }
}
