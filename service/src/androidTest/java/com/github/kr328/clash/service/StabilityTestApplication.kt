package com.github.kr328.clash.service

import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.wrap
import kotlinx.coroutines.runBlocking

class StabilityTestApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        Global.init(this)
    }
}

class ProxyDelayTestService : Service() {
    override fun onBind(intent: Intent): IBinder {
        val profile = filesDir.resolve("stability_profile").apply { mkdirs() }
        profile.resolve("config.yaml").writeText("""
            proxies:
              - {name: Slow, type: http, server: 127.0.0.1, port: ${intent.getIntExtra("port", 1)}}
            proxy-groups:
              - {name: RejectGroup, type: select, proxies: [REJECT]}
              - {name: SlowGroup, type: select, proxies: [Slow]}
            rules: ["MATCH,DIRECT"]
        """.trimIndent())
        runBlocking { Clash.load(profile).await() }
        val manager = ClashManager(this)
        // A test-only reset command drives the real core while its real Binder request is active.
        return object : IClashManager by manager {
            override fun clearOverride(slot: Clash.OverrideSlot) = Clash.reset()
        }.wrap()
    }
}
