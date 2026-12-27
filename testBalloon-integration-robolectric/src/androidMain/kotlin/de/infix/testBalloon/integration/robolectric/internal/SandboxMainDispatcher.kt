package de.infix.testBalloon.integration.robolectric.internal

import de.infix.testBalloon.framework.core.internal.TestExecutionWrapper
import de.infix.testBalloon.framework.shared.internal.TestBalloonInternalApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Supplies a default for [Dispatchers.Main] inside a sandbox.
 *
 * - A test using a `TestScope` gets a [StandardTestDispatcher] sharing its virtual time. As Robolectric runs the test
 *   on the sandbox's main thread, that is where coroutines dispatched to [Dispatchers.Main] run, too.
 * - Otherwise, [platformDispatcher] is used. It dispatches to the sandbox's main looper. Robolectric pauses this looper
 *   by default, so a test must idle it to make progress.
 *
 * A main dispatcher which has already been set, for example via `TestConfig.mainDispatcher`, stays in effect.
 */
@OptIn(ExperimentalCoroutinesApi::class, TestBalloonInternalApi::class)
internal class SandboxMainDispatcher(private val platformDispatcher: MainCoroutineDispatcher) :
    TestExecutionWrapper() {

    /** Executes [action], which sets up an application and runs tests, with the [platformDispatcher] as a default. */
    inline fun <Result> withPlatformDispatcher(action: () -> Result): Result {
        if (!mainDispatcherIsMissing()) return action()

        Dispatchers.setMain(platformDispatcher)
        try {
            return action()
        } finally {
            Dispatchers.resetMain()
        }
    }

    override suspend fun execute(usesTestScope: Boolean, action: suspend () -> Unit) {
        // A previous test may have reset the main dispatcher.
        withPlatformDispatcher {
            if (usesTestScope && platformDispatcherIsActive()) {
                Dispatchers.setMain(testDispatcher())
                try {
                    action()
                } finally {
                    Dispatchers.setMain(platformDispatcher)
                }
            } else {
                action()
            }
        }
    }

    private fun platformDispatcherIsActive() = Dispatchers.Main.immediate === platformDispatcher.immediate

    /** Returns a dispatcher using the scheduler which the test's `TestScope` will use. */
    private suspend fun testDispatcher(): CoroutineDispatcher {
        @OptIn(ExperimentalStdlibApi::class)
        val inheritedDispatcher = currentCoroutineContext()[CoroutineDispatcher] as? TestDispatcher
        // Without an inherited scheduler, the `TestScope` will adopt the main dispatcher's.
        return StandardTestDispatcher(inheritedDispatcher?.scheduler)
    }

    private fun mainDispatcherIsMissing(): Boolean = try {
        Dispatchers.Main.isDispatchNeeded(EmptyCoroutineContext)
        false
    } catch (_: IllegalStateException) {
        true
    }

    companion object {
        /**
         * Returns a [SandboxMainDispatcher], or null if `kotlinx-coroutines-android` is not present.
         *
         * Its dispatcher must be created via [sandboxClassLoader], as it depends on the sandbox's `Looper`.
         */
        fun createOrNull(sandboxClassLoader: ClassLoader): SandboxMainDispatcher? {
            val factoryClass = try {
                sandboxClassLoader.loadClass("kotlinx.coroutines.android.HandlerDispatcherKt")
            } catch (_: ClassNotFoundException) {
                return null
            }

            val looperClass = sandboxClassLoader.loadClass("android.os.Looper")
            val handlerClass = sandboxClassLoader.loadClass("android.os.Handler")
            val mainLooper = looperClass.getMethod("getMainLooper").invoke(null)
            val handler = try {
                // Like Android's own main dispatcher, do not wait for the next frame.
                handlerClass.getMethod("createAsync", looperClass).invoke(null, mainLooper)
            } catch (_: NoSuchMethodException) { // API level < 28
                handlerClass.getConstructor(looperClass).newInstance(mainLooper)
            }

            // Invoke `Handler.asCoroutineDispatcher(name)`.
            val dispatcher = factoryClass.getMethod("from", handlerClass, String::class.java)
                .invoke(null, handler, "Dispatchers.Main")
            return SandboxMainDispatcher(dispatcher as MainCoroutineDispatcher)
        }
    }
}
