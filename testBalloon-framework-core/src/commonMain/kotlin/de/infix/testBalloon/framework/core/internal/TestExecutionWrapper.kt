package de.infix.testBalloon.framework.core.internal

import de.infix.testBalloon.framework.core.Test
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.shared.internal.TestBalloonInternalApi
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A coroutine context element wrapping the execution of each [Test] below it.
 *
 * Unlike [TestConfig.ExecutionTraversal], it executes inside the test's own [TestConfig]. This enables an integration
 * to prepare an environment which depends on the test's effective configuration.
 */
@TestBalloonInternalApi
public abstract class TestExecutionWrapper : AbstractCoroutineContextElement(Key) {
    /**
     * Executes the test via [action], which must be invoked exactly once.
     *
     * If [usesTestScope] is true, [action] will create a [kotlinx.coroutines.test.TestScope] and run the test in it.
     */
    public abstract suspend fun execute(usesTestScope: Boolean, action: suspend () -> Unit)

    internal companion object {
        private val Key = object : CoroutineContext.Key<TestExecutionWrapper> {}

        suspend fun executeWrapped(usesTestScope: Boolean, action: suspend () -> Unit) {
            val wrapper = currentCoroutineContext()[Key]
            if (wrapper != null) wrapper.execute(usesTestScope, action) else action()
        }
    }
}
