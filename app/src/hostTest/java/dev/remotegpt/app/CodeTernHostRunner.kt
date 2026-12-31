package dev.remotegpt.app

import org.robolectric.DefaultTestLifecycle
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import ru.noties.jlatexmath.JLatexMathInitProvider

/** Android registers the library's provider before the app starts. The host JVM loads providers lazily. */
class CodeTernHostRunner(test: Class<*>) : RobolectricTestRunner(test) {
    override fun getTestLifecycleClass() = HostLifecycle::class.java

    class HostLifecycle : DefaultTestLifecycle() {
        override fun prepareTest(test: Any) {
            super.prepareTest(test)
            Robolectric.setupContentProvider(JLatexMathInitProvider::class.java)
        }
    }
}
