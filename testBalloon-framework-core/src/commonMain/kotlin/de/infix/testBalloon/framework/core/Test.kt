package de.infix.testBalloon.framework.core

import de.infix.testBalloon.framework.core.TestFixture.TestEnvelopeContext
import de.infix.testBalloon.framework.core.internal.TestSetupReport
import de.infix.testBalloon.framework.core.internal.runTestAwaitingCompletion
import de.infix.testBalloon.framework.shared.AbstractTest
import de.infix.testBalloon.framework.shared.internal.TestBalloonInternalApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A test containing a test [action] which raises assertion errors on failure.
 *
 * The test action runs in a [Test.ExecutionScope] and may suspend.
 */
public class Test internal constructor(
    parent: TestSuite,
    name: String,
    testConfig: TestConfig,
    private var action: suspend ExecutionScope.() -> Unit
) : TestElement(parent, name = name, testConfig = testConfig),
    AbstractTest {

    /**
     * The scope in which a single [Test] action executes.
     */
    public class ExecutionScope internal constructor(
        internal val test: Test,
        scope: CoroutineScope,
        private val testScopeOrNull: TestScope? = null,
        testTimeout: Duration? = null
    ) : AbstractTest by test,
        CoroutineScope by scope {

        /** The [kotlinx.coroutines.test.TestScope], which must have been enabled by [TestConfig.testScope]. */
        public val testScope: TestScope
            get() = testScopeOrNull
                ?: throw IllegalStateException("$test is not executing in a TestScope.")

        /** The test timeout if set by [TestConfig.testScope], or null. */
        @Suppress("CanBePrimaryConstructorProperty")
        public val testTimeout: Duration? = testTimeout
    }

    override fun setUp(selection: Selection, report: TestSetupReport) {
        setUpReporting(report) {
            super.setUp(selection, report)

            isIncluded = selection.includes(this)
        }
    }

    override suspend fun execute(report: TestExecutionReport) {
        if (isIncluded) {
            executeReporting(report) {
                if (testElementIsEnabled) {
                    testConfig.executeWrapped(this) {
                        ExecutionEnvelope.execute(this) {
                            val blockingEnvelope =
                                TestEnvelopeContext.current()?.envelopeValue() as? TestFixture.BlockingEnvelope
                            val testScopeContext = TestScopeContext.current()

                            if (blockingEnvelope != null) {
                                val inheritableContext = inheritableContext()
                                blockingEnvelope.execute(test = this@Test) {
                                    // TODO: We'd like to use a `runTest` only if `testScopeContext` is present.
                                    //     https://github.com/infix-de/testBalloon/issues/117
                                    runTest(inheritableContext, timeout = testScopeContext?.timeout ?: 60.seconds) {
                                        if (testScopeContext != null) {
                                            ExecutionScope(
                                                test = this@Test,
                                                scope = this,
                                                testScopeOrNull = this,
                                                testTimeout = testScopeContext.timeout
                                            ).action()
                                        } else {
                                            ExecutionScope(test = this@Test, scope = this).action()
                                        }
                                    }
                                }
                            } else {
                                if (testScopeContext != null) {
                                    executeInTestScope(testScopeContext)
                                } else {
                                    coroutineScope {
                                        ExecutionScope(test = this@Test, scope = this).action()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        action = emptyAction
        finalizeExecution()
    }

    /**
     * Executes the test action in [kotlinx.coroutines.test.TestScope].
     */
    private suspend fun Test.executeInTestScope(testScopeContext: TestScopeContext) {
        TestScope(inheritableContext())
            .runTestAwaitingCompletion(timeout = testScopeContext.timeout) TestScope@{
                ExecutionScope(
                    test = this@Test,
                    scope = CoroutineScope(currentCoroutineContext()),
                    testScopeOrNull = this@TestScope,
                    testTimeout = testScopeContext.timeout
                ).action()
            }
    }

    private suspend fun inheritableContext(): CoroutineContext = currentCoroutineContext().minusKey(Job).let {
        @OptIn(ExperimentalStdlibApi::class)
        if (it[CoroutineDispatcher] is TestDispatcher) {
            it
        } else {
            it.minusKey(CoroutineDispatcher)
        }
    }

    /**
     * A coroutine context element wrapping the execution of each [Test] whose coroutine context it is present in.
     *
     * Unlike [TestConfig] wrappers, this context's [execute] function runs inside the test's effective configuration.
     */
    @TestBalloonInternalApi
    public abstract class ExecutionEnvelope : AbstractCoroutineContextElement(Key) {
        /** Executes the test via [testAction], which must be invoked exactly once. */
        public abstract suspend fun execute(test: Test, testAction: suspend () -> Unit)

        internal companion object {
            private val Key = object : CoroutineContext.Key<ExecutionEnvelope> {}

            internal suspend fun execute(test: Test, testAction: suspend () -> Unit) {
                val envelope = currentCoroutineContext()[Key]
                if (envelope != null) envelope.execute(test, testAction) else testAction()
            }
        }
    }

    private companion object {
        val emptyAction: suspend ExecutionScope.() -> Unit = {}
    }
}
