package dev.remotegpt.app

import android.app.Application
import androidx.room.Room
import dev.remotegpt.app.data.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class RemoteApplication : Application() {
    private val servicePrefs by lazy { getSharedPreferences("connection_service", MODE_PRIVATE) }
    private val keepAliveStateFlow by lazy {
        MutableStateFlow(servicePrefs.getBoolean("keep_alive", false))
    }
    val keepAliveState: StateFlow<Boolean> get() = keepAliveStateFlow.asStateFlow()
    var keepAliveRequested: Boolean
        get() = keepAliveStateFlow.value
        set(value) {
            servicePrefs.edit().putBoolean("keep_alive", value).apply()
            keepAliveStateFlow.value = value
        }

    val crashes by lazy { CrashDiagnostics(this) }
    @Volatile private var workbenchInstance: WorkbenchViewModel? = null
    override fun onCreate() { super.onCreate(); AppStrings.initialize(this); crashes.install() }
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Avoid aggressive cache eviction on TRIM_MEMORY_UI_HIDDEN (20) when switching apps briefly;
        // respond to genuine background/critical memory pressure instead.
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            workbenchInstance?.trimMemory()
        }
    }
    val database by lazy {
        Room.databaseBuilder(this, AppDatabase::class.java, "workbench.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6).build()
    }
    val secrets by lazy { SecretStore(this) }
    val settings by lazy { Settings(this) }

    /** One process-wide session owner shared by the Activity and foreground service. */
    @Synchronized fun workbench(): WorkbenchViewModel = workbenchInstance ?: WorkbenchViewModel(this).also { workbenchInstance = it }
}
