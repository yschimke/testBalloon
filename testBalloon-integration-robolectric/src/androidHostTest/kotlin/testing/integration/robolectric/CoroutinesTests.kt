// NOTE: This package name intentionally deviates from the usual scheme, as packages starting with
// "de.infix.testBalloon" would be excluded from Robolectric instrumentation.
package testing.integration.robolectric

import android.os.Looper
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.coroutineContext
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.mainDispatcher
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.withMainDispatcher
import de.infix.testBalloon.integration.robolectric.ApplicationLifetime
import de.infix.testBalloon.integration.robolectric.RobolectricTestSuiteContent
import de.infix.testBalloon.integration.robolectric.robolectric
import de.infix.testBalloon.integration.robolectric.robolectricTestSuite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

val CoroutinesTests by testSuite {
    for (apiLevel in listOf(34, 27)) {
        for (lifetime in ApplicationLifetime.entries) {
            robolectricTestSuite<BasicCoroutinesTestsContent>(
                "basic: API level $apiLevel, lifetime $lifetime",
                testConfig = TestConfig.robolectric {
                    sdk = apiLevel
                    applicationLifetime = lifetime
                }
            )
        }

        for (testScopeIsEnabled in listOf(true, false)) {
            robolectricTestSuite<SuiteLevelTestFixturesTestsContent>(
                "suite-level test fixtures: testScopeIsEnabled=$testScopeIsEnabled, API level $apiLevel",
                testConfig = TestConfig.robolectric {
                    sdk = apiLevel
                    applicationLifetime = ApplicationLifetime.RobolectricTestSuite
                }.testScope(isEnabled = testScopeIsEnabled)
            )

            robolectricTestSuite<TestLevelTestFixturesTestsContent>(
                "test-level test fixtures: testScopeIsEnabled=$testScopeIsEnabled, API level $apiLevel",
                testConfig = TestConfig.robolectric {
                    sdk = apiLevel
                    applicationLifetime = ApplicationLifetime.Test
                }.testScope(isEnabled = testScopeIsEnabled)
            )
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class BasicCoroutinesTestsContent :
    RobolectricTestSuiteContent({
        test("delays use the test scope's virtual time") {
            launch { delay(2.hours) }.join()

            assertEquals(2.hours.inWholeMilliseconds, testScope.currentTime)
        }

        test("runTest inside a test without a test scope", testConfig = TestConfig.testScope(isEnabled = false)) {
            // Warning: This is not recommended, as runTest invokes runBlocking, and nested runBlocking invocations
            // can hang. We're keeping it here as a compatibility check for migrated tests.
            // What to do instead: Use TestBalloon's `TestConfig.testScope(isEnabled = true)` (enabled by default).
            runTest {
                delay(1.hours)
                assertEquals(1.hours.inWholeMilliseconds, currentTime)
            }
        }

        test("Dispatchers.Main can be replaced") {
            Dispatchers.setMain(StandardTestDispatcher(testScope.testScheduler))
            try {
                withContext(Dispatchers.Main) { delay(1.hours) }
                assertEquals(1.hours.inWholeMilliseconds, testScope.currentTime)
            } finally {
                Dispatchers.resetMain()
            }
        }

        test("Dispatchers.Main uses the test scope's virtual time on the main thread") {
            withContext(Dispatchers.Default) {
                withContext(Dispatchers.Main) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    delay(1.hours)
                }
            }

            assertEquals(1.hours.inWholeMilliseconds, testScope.currentTime)
        }

        test(
            "Dispatchers.Main shares the scheduler of a configured test dispatcher",
            testConfig = TestConfig.coroutineContext(UnconfinedTestDispatcher())
        ) {
            withContext(Dispatchers.Main) { delay(1.hours) }

            assertEquals(1.hours.inWholeMilliseconds, testScope.currentTime)
        }

        test(
            "a configured main dispatcher takes precedence",
            testConfig = TestConfig.mainDispatcher(UnconfinedTestDispatcher())
        ) {
            var launched = false
            launch(Dispatchers.Main) { launched = true }
            assertTrue(launched)
        }

        test("withMainDispatcher restores the default afterward") {
            withMainDispatcher(UnconfinedTestDispatcher(testScope.testScheduler)) {
                var launched = false
                launch(Dispatchers.Main) { launched = true }
                assertTrue(launched)
            }

            withContext(Dispatchers.Main) { delay(1.hours) }
            assertEquals(1.hours.inWholeMilliseconds, testScope.currentTime)
        }

        test("Dispatchers.Main.immediate is the main looper's", testConfig = TestConfig.testScope(isEnabled = false)) {
            withContext(Dispatchers.Main.immediate) {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
            }

            var launched = false
            val job = launch(Dispatchers.Main) { launched = true }
            yield()
            assertFalse(launched)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(launched)
            job.join()
        }

        test("Dispatchers.Main without testScope", testConfig = TestConfig.testScope(isEnabled = false).disable()) {
            // TODO: This causes a hang. Using Dispatchers.Main.immediate instead will make it proceed.
            //     See https://github.com/infix-de/testBalloon/issues/119.
            withContext(Dispatchers.Main) {}
        }
    })

internal class SuiteLevelTestFixturesTestsContent :
    RobolectricTestSuiteContent({
        testFixture {
            Dispatchers.Main.immediate
        } closeWith {
            // Check dispatcher availability outside any test.
            Dispatchers.Main.immediate.isDispatchNeeded(currentCoroutineContext())
        } asParameterForAll {
            test("main dispatcher is accessible") {
                assertSame(Dispatchers.Main.immediate, it)
            }

            test("main dispatcher is accessible again") {
                assertSame(Dispatchers.Main.immediate, it)
            }
        }
    })

internal class TestLevelTestFixturesTestsContent :
    RobolectricTestSuiteContent({
        testFixture {
            Dispatchers.Main.immediate
        } closeWith {
            // Check dispatcher availability outside any test.
            Dispatchers.Main.immediate.isDispatchNeeded(currentCoroutineContext())
        } asParameterForEach {
            test("main dispatcher is accessible") {
                assertSame(Dispatchers.Main.immediate, it)
            }

            test("main dispatcher is accessible again") {
                assertSame(Dispatchers.Main.immediate, it)
            }
        }
    })
