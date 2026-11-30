package com.github.kr328.clash.design.adapter

import android.app.Application
import android.view.ContextThemeWrapper
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.ProxyGroup
import com.github.kr328.clash.core.model.ProxyDelayResult
import com.github.kr328.clash.core.model.ProxyDelayStatus
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.ui.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
class ProxyDelayStateTest {
    @Test
    fun groupAndSelectedNodeStayIdenticalDuringSamePageRebuilds() {
        for (groupFirst in listOf(true, false)) {
            val config = ProxyViewConfig(ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppThemeLight), 2)
            val adapters = List(2) { ProxyAdapter(config) {} }
            val pages = ProxyPageAdapter(Surface(), config, adapters) {}
            val selected = ProxyState("AWJP-TCP-Reality")
            fun load(index: Int, groupDelay: Int, nodeDelay: Int) {
                val node = Proxy("AWJP-TCP-Reality", "AWJP-TCP-Reality", "Vless", "Vless",
                    nodeDelay, ProxyDelayStatus.Success, false, listOf("AWJP-TCP-Reality"))
                val group = Proxy("Node Selection", "Node Selection", "Selector", "Selector",
                    groupDelay, ProxyDelayStatus.Success, true, listOf("Node Selection", node.name))
                pages.updateAdapter(index, "Page-$index", ProxyGroup("Selector",
                    if (groupFirst) listOf(group, node) else listOf(node, group), node.name),
                    selected, mapOf(group.name to selected), pages.delayRevision)
            }
            fun assertSameNumber(expected: String? = null) {
                val visible = adapters.flatMap { it.states }
                visible.forEach { it.update(true) }
                visible.forEach { assertSame("Cards for the same node must reference one result object", visible.first().delayState, it.delayState) }
                assertEquals("Group and AWJP must display the same state after every page rebuild",
                    1, visible.map { it.delayText }.distinct().size)
                if (expected != null) assertEquals(expected, visible.first().delayText)
            }
            load(0, 111, 111)
            load(0, 112, 113)
            assertSameNumber("113")
            load(1, 120, 121)
            assertSameNumber("121")
            pages.beginDelayTest(0)
            assertSameNumber("")
            pages.updateDelayResult(0, ProxyDelayResult("AWJP-TCP-Reality", "https://www.youtube.com/generate_204",
                123, 123, ProxyDelayStatus.Success, null))
            pages.finishDelayTest(0, ProxyDelayStatus.Failure)
            assertSameNumber("123")
            load(0, 124, 125)
            assertSameNumber("125")
        }
    }
}
