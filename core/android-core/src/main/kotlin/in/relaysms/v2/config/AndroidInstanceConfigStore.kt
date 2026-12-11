package `in`.relaysms.v2.config

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import relay.InstanceConfig

/**
 * Stores public per-instance configuration (relay URL, Supabase URL/publishable key, public
 * Firebase options) under noBackupFilesDir and initializes the default FirebaseApp dynamically at
 * runtime without google-services.json or BuildConfig instance constants.
 */
class AndroidInstanceConfigStore(
    context: Context,
    private val dirName: String = DEFAULT_DIR_NAME,
    private val fileName: String = DEFAULT_FILE_NAME
) {
    private val appContext = context.applicationContext
    private val configDir = File(appContext.noBackupFilesDir, dirName)
    private val configFile = File(configDir, fileName)

    fun hasConfig(): Boolean = synchronized(ioLock) { configFile.isFile }

    fun loadOrNull(): InstanceConfig? = synchronized(ioLock) {
        if (!configFile.isFile) return@synchronized null
        return@synchronized runCatching {
            InstanceConfig.parseJson(configFile.readText(StandardCharsets.UTF_8))
        }.getOrNull()
    }

    fun save(config: InstanceConfig) {
        synchronized(ioLock) {
            if (!configDir.exists() && !configDir.mkdirs() && !configDir.isDirectory) {
                throw IllegalStateException("Cannot create config directory")
            }
            val tmp = File(configDir, "$fileName.tmp.${Process.myPid()}.${Thread.currentThread().threadId()}")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(config.toJson().toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                Files.move(
                    tmp.toPath(),
                    configFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    fun delete() {
        synchronized(ioLock) {
            if (configFile.exists()) configFile.delete()
        }
    }

    fun ensureFirebaseInitialized(context: Context = appContext): Boolean {
        val cfg = loadOrNull() ?: return false
        return ensureFirebaseInitialized(context, cfg)
    }

    fun ensureFirebaseInitialized(context: Context, cfg: InstanceConfig): Boolean {
        val targetContext = context.applicationContext
        synchronized(firebaseLock) {
            val existing = FirebaseApp.getApps(targetContext)
                .firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
            if (existing != null) {
                val opts = existing.options
                val matches = opts.apiKey == cfg.firebaseApiKey &&
                    opts.applicationId == cfg.firebaseAppId &&
                    opts.gcmSenderId == cfg.firebaseSenderId &&
                    opts.projectId == cfg.firebaseProjectId
                if (matches) return true
                runCatching { existing.delete() }
            }
            val options = FirebaseOptions.Builder()
                .setApiKey(cfg.firebaseApiKey)
                .setApplicationId(cfg.firebaseAppId)
                .setGcmSenderId(cfg.firebaseSenderId)
                .setProjectId(cfg.firebaseProjectId)
                .build()
            FirebaseApp.initializeApp(targetContext, options)
            return true
        }
    }

    companion object {
        const val DEFAULT_DIR_NAME = "relay_config"
        const val DEFAULT_FILE_NAME = "instance_config.json"

        private val ioLock = Any()
        private val firebaseLock = Any()

        fun ensureFirebaseInitialized(context: Context): Boolean =
            AndroidInstanceConfigStore(context).ensureFirebaseInitialized(context)
    }
}

private object Process {
    fun myPid(): Int = android.os.Process.myPid()
}
