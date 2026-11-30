package com.github.kr328.clash.service

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ProxyDelayCompletion
import com.github.kr328.clash.core.model.ProxyDelayStatus
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.service.clash.clashRuntime
import com.github.kr328.clash.service.clash.module.Module
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.IProxyDelayObserver
import com.github.kr328.clash.service.remote.unwrap
import kotlinx.coroutines.*
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ProxyStabilityTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var manager: IClashManager
    private lateinit var connection: ServiceConnection
    private lateinit var server: ServerSocket

    @Before
    fun setUp() {
        server = ServerSocket(0)
        server.soTimeout = 5000
        val connected = CountDownLatch(1)
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                manager = requireNotNull(binder).unwrap(IClashManager::class)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val context = instrumentation.targetContext
        assertTrue(context.bindService(Intent(context, ProxyDelayTestService::class.java)
            .putExtra("port", server.localPort), connection, Context.BIND_AUTO_CREATE))
        assertTrue("Real remote Binder did not connect", connected.await(10, TimeUnit.SECONDS))
    }

    @After
    fun tearDown() {
        instrumentation.targetContext.unbindService(connection)
        server.close()
    }

    @Test
    fun testCompletionAndFailureAcrossRealBinder() = runBlocking {
        var reports = 0
        val completed = manager.testProxyGroup("RejectGroup", IProxyDelayObserver {
            assertEquals(ProxyDelayStatus.NotApplicable, it.status)
            reports++
            true
        })
        assertEquals(ProxyDelayCompletion.Status.Completed, completed.status)
        assertNull(completed.error)
        assertEquals(1, reports)
        val failed = manager.testProxyGroup("MissingGroup", IProxyDelayObserver { true })
        assertEquals(ProxyDelayCompletion.Status.Failed, failed.status)
        assertTrue(requireNotNull(failed.error).contains("MissingGroup"))
    }

    @Test
    fun testObserverCancellationAcrossRealBinder() = runBlocking {
        val result = manager.testProxyGroup("RejectGroup", IProxyDelayObserver { false })
        assertEquals(ProxyDelayCompletion.Status.Cancelled, result.status)
        assertNull(result.error)
        assertEquals(ProxyDelayCompletion.Status.Completed,
            manager.testProxyGroup("RejectGroup", IProxyDelayObserver { true }).status)
    }

    @Test
    fun testResetCancelsActiveProbeAcrossRealBinder() = runBlocking {
        val request = async(Dispatchers.IO) {
            manager.testProxyGroup("SlowGroup", IProxyDelayObserver { fail("Stale result delivered"); true })
        }
        withContext(Dispatchers.IO) { server.accept() }.use {
            manager.clearOverride(Clash.OverrideSlot.Session)
            val result = withTimeout(3000) { request.await() }
            assertEquals(ProxyDelayCompletion.Status.Cancelled, result.status)
            assertNull(result.error)
        }
    }

    @Test
    fun testCallerCancellationClosesProbeConnection() = runBlocking {
        val request = launch(Dispatchers.IO) {
            manager.testProxyGroup("SlowGroup", IProxyDelayObserver { true })
        }
        withContext(Dispatchers.IO) { server.accept() }.use { socket ->
            request.cancelAndJoin()
            socket.soTimeout = 3000
            withContext(Dispatchers.IO) {
                val buffer = ByteArray(4096)
                while (socket.getInputStream().read(buffer) != -1) { }
            }
            assertTrue(request.isCancelled)
        }
    }

    @Test
    fun testRuntimeJoinsModulesBeforeReset() = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val profile = instrumentation.targetContext.filesDir.resolve("local_profile").apply { mkdirs() }
        profile.resolve("config.yaml").writeText("proxies: [{name: Local, type: direct}]\nproxy-groups: [{name: Keep, type: select, proxies: [Local]}]\nrules: [\"MATCH,DIRECT\"]\n")
        val runtime = scope.clashRuntime(onFailure = { fail(it.toString()) }) {
            Clash.load(profile).await()
            install(object : Module<Unit>(object : Service() {
                override fun onBind(intent: Intent?): IBinder? = null
            }) {
                override suspend fun run() {
                    started.complete(Unit)
                    try { awaitCancellation() } finally {
                        withContext(NonCancellable) {
                            delay(50)
                            assertEquals("Selector", Clash.queryGroup("Keep", ProxySort.Default).type)
                            cleaned.complete(Unit)
                        }
                    }
                }
            })
            started.await()
        }
        runtime.launch()
        withTimeout(5000) { scope.coroutineContext.job.children.toList().joinAll() }
        assertTrue(cleaned.isCompleted)
        assertEquals("Unknown", Clash.queryGroup("Keep", ProxySort.Default).type)
        scope.cancel()
    }
}
