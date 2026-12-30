package de.infix.testBalloon.integration.robolectric.internal

import de.infix.testBalloon.framework.core.Test
import de.infix.testBalloon.framework.core.internal.TestExecutionWrappingContext
import de.infix.testBalloon.framework.core.withMainDispatcher
import de.infix.testBalloon.framework.shared.internal.TestBalloonInternalApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import org.robolectric.internal.bytecode.Sandbox
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Returns a [mainDispatcherContext] if `kotlinx-coroutines-android` is present, otherwise an empty one.
 */
internal fun Sandbox.mainDispatcherContext(): CoroutineContext {
    // The dispatcher context must be created via `robolectricClassLoader`, as it depends on the sandbox's `Looper`.

    val factoryClass = try {
        robolectricClassLoader.loadClass("kotlinx.coroutines.android.HandlerDispatcherKt")
    } catch (_: ClassNotFoundException) {
        return EmptyCoroutineContext
    }

    val looperClass = robolectricClassLoader.loadClass("android.os.Looper")
    val handlerClass = robolectricClassLoader.loadClass("android.os.Handler")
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
    return SandboxMainDispatcherContext(dispatcher as MainCoroutineDispatcher)
}

/**
 * A coroutine context element wrapping the execution of each [Test] with a Sandbox dispatcher.
 *
 * - A test using a `TestScope` gets a [StandardTestDispatcher] sharing its virtual time. As Robolectric runs the test
 *   on the sandbox's main thread, that is where coroutines dispatched to [Dispatchers.Main] run, too.
 * - Otherwise, [platformDispatcher] is used. It dispatches to the sandbox's main looper. Robolectric pauses this looper
 *   by default, so a test must idle it to make progress.
 *
 * A main dispatcher which has already been set, for example via `TestConfig.mainDispatcher`, stays in effect.
 */
@OptIn(TestBalloonInternalApi::class)
private class SandboxMainDispatcherContext(private val platformDispatcher: MainCoroutineDispatcher) :
    TestExecutionWrappingContext() {

    override suspend fun execute(usesTestScope: Boolean, action: suspend () -> Unit) {
        // The main dispatcher may be missing because a previous test has reset it.
        if (!mainDispatcherIsPresent() || platformDispatcherIsActive()) {
            withMainDispatcher(if (usesTestScope) testDispatcher() else platformDispatcher, action)
        } else {
            action()
        }
    }

    private fun mainDispatcherIsPresent(): Boolean = try {
        Dispatchers.Main.isDispatchNeeded(EmptyCoroutineContext) // invoked to check if it throws
        true
    } catch (_: IllegalStateException) {
        false
    }

    private fun platformDispatcherIsActive() = Dispatchers.Main.immediate === platformDispatcher.immediate

    /** Returns a dispatcher using the scheduler which the test's `TestScope` will use. */
    private suspend fun testDispatcher(): CoroutineDispatcher {
        @OptIn(ExperimentalStdlibApi::class)
        val inheritedDispatcher = currentCoroutineContext()[CoroutineDispatcher] as? TestDispatcher
        // Without an inherited scheduler, the `TestScope` will adopt the main dispatcher's.
        return StandardTestDispatcher(inheritedDispatcher?.scheduler)
    }
}
