package dev.remotegpt.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.historyMasterKey

/** Device tests always use the QA app's Android Keystore and packaged Room schemas. */
internal object HistoryTestPlatform {
    fun masterKey() = historyMasterKey()
    fun schema(path: String) = InstrumentationRegistry.getInstrumentation().context.assets.open(path)
}
