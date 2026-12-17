package `in`.relaysms.v2.config

import android.content.Context
import `in`.relaysms.v2.storage.writeFileAtomically
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Configured device role(s): unconfigured, Sender-only, Receiver-only, or dual-slot Both.
 */
enum class AppMode {
    UNCONFIGURED,
    SENDER,
    RECEIVER,
    BOTH;

    /** Returns true when the Sender role is active ([SENDER] or [BOTH]). */
    fun includesSender(): Boolean = this == SENDER || this == BOTH

    /** Returns true when the Receiver role is active ([RECEIVER] or [BOTH]). */
    fun includesReceiver(): Boolean = this == RECEIVER || this == BOTH

    /** Returns the combined mode produced by granting [added] on top of this mode. */
    fun withAddedRole(added: AppMode): AppMode {
        val hasSender = includesSender() || added.includesSender()
        val hasReceiver = includesReceiver() || added.includesReceiver()
        return when {
            hasSender && hasReceiver -> BOTH
            hasSender -> SENDER
            hasReceiver -> RECEIVER
            else -> UNCONFIGURED
        }
    }
}

internal fun parsePersistedAppMode(raw: String): AppMode {
    val trimmed = raw.trim()
    return AppMode.entries.firstOrNull { it.name == trimmed } ?: AppMode.UNCONFIGURED
}

/**
 * Persists the active device mode ([AppMode.SENDER], [AppMode.RECEIVER], or [AppMode.BOTH]) atomically
 * under `noBackupFilesDir`. Defaults fail-closed to [AppMode.UNCONFIGURED] when missing or unreadable.
 */
class AndroidRoleStore(
    context: Context,
    dirName: String = DEFAULT_DIR_NAME,
    fileName: String = DEFAULT_FILE_NAME
) {
    private val appContext: Context = context.applicationContext ?: context
    private val rolePath: Path = appContext.noBackupFilesDir.toPath().resolve(dirName).resolve(fileName)

    fun mode(): AppMode = synchronized(ioLock) {
        if (!Files.isRegularFile(rolePath)) return@synchronized AppMode.UNCONFIGURED
        return@synchronized runCatching {
            val raw = String(Files.readAllBytes(rolePath), StandardCharsets.UTF_8)
            parsePersistedAppMode(raw)
        }.getOrDefault(AppMode.UNCONFIGURED)
    }

    fun setMode(mode: AppMode) {
        synchronized(ioLock) {
            if (mode == AppMode.UNCONFIGURED) {
                Files.deleteIfExists(rolePath)
                return
            }
            writeFileAtomically(
                target = rolePath,
                tmpPrefix = "role-",
                bytes = mode.name.toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    fun clear() {
        synchronized(ioLock) {
            Files.deleteIfExists(rolePath)
        }
    }

    companion object {
        const val DEFAULT_DIR_NAME = "relay_role"
        const val DEFAULT_FILE_NAME = "app_mode"
        private val ioLock = Any()
    }
}
