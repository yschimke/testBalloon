@file:OptIn(TestBalloonInternalApi::class)

package de.infix.testBalloon.integration.robolectric.internal

import de.infix.testBalloon.framework.core.Test
import de.infix.testBalloon.framework.core.TestElement
import de.infix.testBalloon.framework.core.TestScopeContext
import de.infix.testBalloon.framework.core.internal.logDebug
import de.infix.testBalloon.framework.core.testPlatform
import de.infix.testBalloon.framework.core.withMainDispatcher
import de.infix.testBalloon.framework.shared.internal.Constants
import de.infix.testBalloon.framework.shared.internal.TestBalloonInternalApi
import de.infix.testBalloon.integration.robolectric.RobolectricSettings
import de.infix.testBalloon.integration.robolectric.RobolectricTestSuiteContent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import local.org.robolectric.runner.common.ExperimentalRunnerApi
import local.org.robolectric.runner.common.ManifestResolver
import local.org.robolectric.runner.common.RobolectricDependencies
import local.org.robolectric.runner.common.SandboxConfigurator
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.interceptors.AndroidInterceptors
import org.robolectric.internal.AndroidSandbox
import org.robolectric.internal.SandboxManager
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import org.robolectric.internal.bytecode.Interceptors
import org.robolectric.pluginapi.Sdk
import org.robolectric.pluginapi.config.ConfigurationStrategy
import org.robolectric.plugins.SdkCollection
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.reflect.KClass
import kotlin.reflect.jvm.javaMethod

internal val TestElement.robolectricContext
    get() = testElementParameter(RobolectricContext.Key) ?: RobolectricContext.defaultContext

/**
 * A Robolectric context as a test element parameter.
 */
@OptIn(ExperimentalRunnerApi::class)
internal class RobolectricContext(
    val testElement: TestElement?,
    val config: Config,
    val settings: RobolectricSettings?
) : TestElement.KeyedParameter(Key) {
    companion object {
        val Key = object : Key<RobolectricContext> {}

        private val dependencies = RobolectricDependencies.create()

        private val defaultConfiguration: ConfigurationStrategy.Configuration =
            dependencies.configurationStrategy.getConfig(
                RobolectricTestSuiteContent::class.java,
                RobolectricTestSuiteContent::register.javaMethod
            )

        val defaultConfig: Config = defaultConfiguration.get(Config::class.java)

        val sdkCollection: SdkCollection = dependencies.injector.getInstance(SdkCollection::class.java)

        val defaultContext by lazy { RobolectricContext(testElement = null, config = defaultConfig, settings = null) }
    }

    private val manifest = ManifestResolver.resolveManifest(config) // uses: config.manifest

    private val configuration: ConfigurationStrategy.Configuration =
        dependencies.configurationStrategy.getConfig(
            RobolectricTestSuiteContent::class.java,
            RobolectricTestSuiteContent::register.javaMethod
        ).apply {
            map()[Config::class.java] = config
            settings?.conscryptMode?.let { map()[ConscryptMode.Mode::class.java] = it }
            settings?.graphicsMode?.let { map()[GraphicsMode.Mode::class.java] = it }
        }

    private val sandbox: AndroidSandbox by lazy {
        val defaultSdk: Sdk by lazy { dependencies.sdkPicker.selectSdks(configuration, manifest).first() }

        val sdk = (config.sdk.firstOrNull()?.let { sdkCollection.getSdk(it) } ?: defaultSdk).also {
            logDebug { "${testPlatform.displayName}: Using Robolectric configured for $it" }
        }

        val instrumentationConfiguration = run {
            val builder = InstrumentationConfiguration.newBuilder()
            val interceptors = Interceptors(AndroidInterceptors.all())
            dependencies.androidConfigurer.configure(builder, interceptors)
            dependencies.androidConfigurer.withConfig(builder, config) // uses: config.{shadows,instrumentedPackages}

            settings?.portableClasses?.forEach {
                builder.doNotAcquireClass(it.java)
            }
            settings?.portablePackages?.forEach {
                // Always make a notation a full package name, even if it does not end with '.'.
                builder.doNotAcquirePackage(if (it.endsWith('.')) it else "$it.")
            }
            builder
                .doNotAcquirePackage("${Constants.PACKAGE_BASE_NAME}.")
                .doNotAcquireCoroutines()
                .build()
        }

        dependencies.sandboxManager.androidSandbox(instrumentationConfiguration, sdk, configuration).also {
            configureSandbox(it)
        }
    }

    private fun configureSandbox(sandbox: AndroidSandbox) {
        SandboxConfigurator(
            dependencies.androidConfigurer,
            dependencies.shadowProviders,
            dependencies.classHandlerBuilder
        ).configureSandbox(sandbox, config, sandbox.sdk) // uses: config.shadows
    }

    /**
     * Returns a Robolectric sandbox-instrumented Java class for [suiteClass].
     */
    @Suppress("UNCHECKED_CAST")
    fun <Type : Any> instrumentedClass(suiteClass: KClass<out Type>): Class<Type> =
        sandbox.robolectricClassLoader.loadClass(suiteClass.qualifiedName) as Class<Type>

    private var applicationLifecycleTestElement: TestElement? = null
    val applicationLifecycleStarted get() = applicationLifecycleTestElement != null

    /**
     * Executes [action] in a Robolectric sandbox test environment with a fresh application setup.
     */
    suspend fun withApplicationLifecycle(testElement: TestElement, action: suspend () -> Unit) {
        require(!applicationLifecycleStarted) {
            "Cannot start an application lifecycle in $testElement." +
                " A lifecycle has already been started by $applicationLifecycleTestElement."
        }
        applicationLifecycleTestElement = testElement

        try {
            val testEnvironment = sandbox.testEnvironment

            val inheritableContext = inheritableContext()

            // Robolectric reuses a sandbox across suites whose configurations differ in shadows only.
            configureSandbox(sandbox)

            onSandboxMainThread {
                testEnvironment.setUpApplicationState(
                    testElement.testElementPath.asFileName(),
                    configuration,
                    manifest
                )

                try {
                    // Ui tests using Compose test rules must run on the Robolectric sandbox main thread. Otherwise,
                    // the following exception will be thrown (see issue #82):
                    //     "UnsupportedOperationException: main looper can only be controlled from main thread."
                    runBlocking(inheritableContext + sandboxMainDispatcherExecutionEnvelope()) {
                        if (testElement is Test || mainDispatcherIsPresent()) {
                            action()
                        } else {
                            // Suite-level test fixtures close outside any test, so provide a main dispatcher for them,
                            // but not a test dispatcher, as this would make all tests within the test suite inherit it.
                            withMainDispatcher(mainLooperDispatcher, action)
                        }
                    }
                } finally {
                    testEnvironment.tearDownApplication()
                    testEnvironment.resetState()
                }
            }
        } finally {
            applicationLifecycleTestElement = null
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
     * Returns a coroutine context element providing each [Test] with a Sandbox main dispatcher if necessary.
     *
     * - A main dispatcher which has already been set, for example via `TestConfig.mainDispatcher`, stays in effect.
     * - Otherwise a test using a `TestScope` gets a [StandardTestDispatcher] sharing its virtual time. As Robolectric
     *   runs the test on the sandbox's main thread, that is where coroutines dispatched to [Dispatchers.Main] run, too.
     * - Otherwise a sandbox dispatcher is used, which dispatches to the sandbox's main looper. Robolectric pauses this
     *   looper by default, so a test must idle it to make progress.
     */
    private fun sandboxMainDispatcherExecutionEnvelope(): Test.ExecutionEnvelope = object : Test.ExecutionEnvelope() {
        override suspend fun execute(test: Test, testAction: suspend () -> Unit) {
            fun platformDispatcherIsActive() = Dispatchers.Main.immediate === mainLooperDispatcher.immediate

            if (!mainDispatcherIsPresent() || platformDispatcherIsActive()) {
                val mainDispatcher = if (TestScopeContext.current() != null) {
                    @OptIn(ExperimentalStdlibApi::class)
                    val inheritedDispatcher = currentCoroutineContext()[CoroutineDispatcher] as? TestDispatcher
                    // Without an inherited scheduler, the `TestScope` will adopt the main dispatcher's.
                    StandardTestDispatcher(inheritedDispatcher?.scheduler)
                } else {
                    mainLooperDispatcher
                }
                withMainDispatcher(mainDispatcher) {
                    testAction()
                }
            } else {
                testAction()
            }
        }
    }

    private fun mainDispatcherIsPresent(): Boolean = try {
        Dispatchers.Main.isDispatchNeeded(EmptyCoroutineContext) // invoked to check if it throws
        true
    } catch (_: IllegalStateException) {
        false
    }

    /**
     * Returns a Robolectric main dispatcher based on the sandbox's `Looper`.
     */
    private val mainLooperDispatcher: MainCoroutineDispatcher by lazy {
        // The dispatcher must be created via `robolectricClassLoader`, as it depends on the sandbox's `Looper`.

        val handlerDispatcherKtFileFacadeClass =
            sandbox.robolectricClassLoader.loadClass("kotlinx.coroutines.android.HandlerDispatcherKt")
        val looperClass = instrumentedClass(android.os.Looper::class)
        val handlerClass = instrumentedClass(android.os.Handler::class)
        val mainLooper = looperClass.getMethod("getMainLooper").invoke(null)
        val handler = try {
            // Like Android's own main dispatcher, do not wait for the next frame.
            handlerClass.getMethod("createAsync", looperClass).invoke(null, mainLooper)
        } catch (_: NoSuchMethodException) { // API level < 28
            handlerClass.getConstructor(looperClass).newInstance(mainLooper)
        }

        // Invoke `Handler.asCoroutineDispatcher(name)`.
        handlerDispatcherKtFileFacadeClass.getMethod("from", handlerClass, String::class.java)
            .invoke(null, handler, "Dispatchers.Robolectric.Main") as MainCoroutineDispatcher
    }

    internal fun onSandboxMainThread(action: () -> Unit) {
        sandbox.runOnMainThread {
            withSandboxContextClassLoader {
                action()
            }
        }
    }

    /**
     * Executes [action] with a Thread-local sandbox class loader in effect.
     */
    private fun <Result> withSandboxContextClassLoader(action: () -> Result): Result {
        val originalContextClassLoader = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = sandbox.robolectricClassLoader
        try {
            return action()
        } finally {
            Thread.currentThread().contextClassLoader = originalContextClassLoader
        }
    }
}

/**
 * Returns the sandbox for [instrumentationConfiguration], [sdk], and the modes set in [configuration].
 *
 * `SandboxManager.getAndroidSandbox` is internal to Robolectric, and its parameters differ between versions:
 * Robolectric 4.19 dropped `SQLiteMode.Mode`. Looking up each argument by its parameter type supports both variants.
 */
private fun SandboxManager.androidSandbox(
    instrumentationConfiguration: InstrumentationConfiguration,
    sdk: Sdk,
    configuration: ConfigurationStrategy.Configuration
): AndroidSandbox {
    val method = SandboxManager::class.java.methods.single { it.name == "getAndroidSandbox" }
    val arguments = method.parameterTypes.map { type ->
        when (type) {
            InstrumentationConfiguration::class.java -> instrumentationConfiguration
            Sdk::class.java -> sdk
            else -> configuration.get(type)
        }
    }
    return try {
        method.invoke(this, *arguments.toTypedArray()) as AndroidSandbox
    } catch (exception: InvocationTargetException) {
        throw exception.targetException
    }
}

/**
 * Excludes `kotlinx-coroutines-core` and `kotlinx-coroutines-test` from being re-loaded by the sandbox.
 *
 * TestBalloon runs tests, including those inside a sandbox, with coroutines from the outside JVM. If a sandbox had its
 * own incarnation of the coroutines library, the test's code could not access a `TestScope` created by TestBalloon,
 * and would not recognize the dispatcher and job in its coroutine context.
 *
 * Integrations like `kotlinx-coroutines-android` depend on classes which only exist inside the sandbox. These must
 * still be loaded there. As they share the `kotlinx.coroutines` package prefix, the shared packages are listed one by
 * one.
 */
private fun InstrumentationConfiguration.Builder.doNotAcquireCoroutines() = apply {
    // Classes residing directly in `kotlinx.coroutines`: These start with an uppercase letter, unlike subpackages.
    for (initial in 'A'..'Z') doNotAcquirePackage("$COROUTINES_PACKAGE.$initial")

    for (subpackage in sharedSubpackages) doNotAcquirePackage("$COROUTINES_PACKAGE.$subpackage.")
}

private const val COROUTINES_PACKAGE = "kotlinx.coroutines"

private val sharedSubpackages = listOf(
    "channels",
    "debug",
    "flow",
    "future",
    "internal",
    "intrinsics",
    "scheduling",
    "selects",
    "stream",
    "sync",
    "test",
    "time"
)
