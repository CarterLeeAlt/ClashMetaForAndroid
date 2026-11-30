package com.github.kr328.clash.design.adapter

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.ProxyGroup
import com.github.kr328.clash.core.model.ProxyDelayResult
import com.github.kr328.clash.core.model.ProxyDelayStatus
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.component.ProxyPageFactory
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.component.ProxyViewState
import com.github.kr328.clash.design.model.ProxyPageState
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.model.ProxyDelayState
import com.github.kr328.clash.design.ui.Surface
import com.github.kr328.clash.design.util.*

class ProxyPageAdapter(
    private val surface: Surface,
    private val config: ProxyViewConfig,
    private val adapters: List<ProxyAdapter>,
    private val stateChanged: (Int) -> Unit,
) : RecyclerView.Adapter<ProxyPageFactory.Holder>() {
    private val factory = ProxyPageFactory(config)
    private var parent: RecyclerView? = null
    private data class DelayChain(val names: List<String>, val revision: Long)
    private val delayStates = mutableMapOf<String, ProxyDelayState>()
    private val delayChains = mutableMapOf<String, DelayChain>()
    private var selections = emptyMap<String, ProxyState>()
    private val pendingTests = List(adapters.size) { mutableSetOf<String>() }

    var delayRevision: Long = 0
        private set

    val states = List(adapters.size) { ProxyPageState() }

    fun beginDelayQuery(): Long = ++delayRevision

    fun updateAdapter(
        position: Int,
        groupName: String,
        group: ProxyGroup,
        parent: ProxyState,
        links: Map<String, ProxyState>,
        queryRevision: Long
    ) {
        selections = links
        val proxies = group.proxies
        val queried = proxies.map { it to it.delayChain }
        queried.forEach { (_, queriedChain) ->
            var chain = queriedChain
            for ((index, name) in chain.withIndex()) {
                val cachedChain = delayChains[name]
                if (cachedChain != null && cachedChain.revision > queryRevision) {
                    chain = chain.take(index) + cachedChain.names
                    break
                }
            }
            chain.forEachIndexed { index, name -> updateDelayChain(name, chain.drop(index), queryRevision) }
        }
        if (group.type in listOf("Selector", "URLTest", "Fallback")) {
            val selectedChain = delayChains[group.now]?.names
            val chain = if (selectedChain.isNullOrEmpty()) emptyList() else listOf(groupName) + selectedChain
            updateDelayChain(groupName, chain, queryRevision)
            parent.now = delayChains.getValue(groupName).names.getOrNull(1) ?: ""
        } else {
            parent.now = group.now
        }
        val incoming = mutableMapOf<String, Proxy>()
        queried.forEach { (proxy, queriedChain) ->
            val chain = delayChains[proxy.name]?.names ?: emptyList()
            proxy.delayChain = chain
            val target = chain.lastOrNull()
            if (target != null && chain == queriedChain && (target !in incoming || proxy.name == target)) {
                incoming[target] = proxy
            }
        }
        incoming.forEach { (target, proxy) ->
            val cached = delayStates[target]
            if (cached == null || cached.revision <= queryRevision && pendingTests.none { target in it }) {
                updateDelayState(target, proxy.delay, proxy.delayStatus, queryRevision)
            }
        }
        val states = proxies.map {
            val link = if (it.isGroup) links[it.name] else null
            ProxyViewState(config, it, parent, link, delayStateFor(it.delayChain))
        }
        adapters[position].apply {
            this.selectable = group.type == "Selector"
            this.states = states
            notifyDataSetChanged()
        }

        requestRedrawVisible()
    }

    fun requestRedrawVisible() {
        factory.fromRoot(parent?.firstVisibleView ?: return)
            .recyclerView.invalidateChildren()
    }

    fun beginDelayTest(position: Int) {
        finishDelayTest(position, ProxyDelayStatus.Untested)
        val names = adapters[position].states.mapNotNull { it.proxy.delayChain.lastOrNull() }.distinct()
        pendingTests[position].addAll(names)
        val revision = ++delayRevision
        names.forEach { name ->
            updateDelayState(name, 0, ProxyDelayStatus.Testing, revision)
        }
    }

    fun updateDelayResult(position: Int, result: ProxyDelayResult) {
        pendingTests[position].remove(result.name)
        updateDelayState(result.name, result.delay, result.status, ++delayRevision)
    }

    fun finishDelayTest(position: Int, pendingStatus: ProxyDelayStatus) {
        val pending = pendingTests[position].toList()
        pendingTests[position].clear()
        val revision = ++delayRevision
        pending.forEach { name ->
            if (delayStates[name]?.status == ProxyDelayStatus.Testing && pendingTests.none { name in it }) {
                updateDelayState(name, 0, pendingStatus, revision)
            }
        }
    }

    fun resetDelayResults() {
        delayRevision++
        pendingTests.forEach { it.clear() }
        delayStates.clear()
        delayChains.clear()
        adapters.forEach { adapter ->
            adapter.states.forEach { state ->
                state.delayState = delayStateFor(state.proxy.delayChain)
            }
            adapter.notifyItemRangeChanged(0, adapter.itemCount)
        }
    }

    private fun delayStateFor(chain: List<String>): ProxyDelayState {
        val target = chain.lastOrNull() ?: return ProxyDelayState(0, ProxyDelayStatus.Untested, 0)
        return delayStates.getOrPut(target) { ProxyDelayState(0, ProxyDelayStatus.Untested, 0) }
    }

    private fun updateDelayState(name: String, delay: Int, status: ProxyDelayStatus, revision: Long) {
        val shared = delayStateFor(listOf(name))
        val changed = shared.delay != delay || shared.status != status
        shared.delay = delay
        shared.status = status
        shared.revision = revision
        if (!changed) return
        adapters.forEach { adapter ->
            adapter.states.forEachIndexed { index, state ->
                if (state.delayState === shared) {
                    adapter.notifyItemChanged(index)
                }
            }
        }
    }

    fun selectDelayTarget(group: String, name: String) {
        val chain = listOf(group) + delayChains.getValue(name).names
        updateDelayChain(group, chain, ++delayRevision)
        requestRedrawVisible()
    }

    private fun updateDelayChain(name: String, chain: List<String>, revision: Long) {
        val previous = delayChains[name]
        if (previous != null && previous.revision > revision) return
        delayChains[name] = DelayChain(chain, revision)
        chain.getOrNull(1)?.let { selections[name]?.now = it }
        if (previous?.names == chain) return
        delayChains.toMap().forEach { (root, binding) ->
            val index = binding.names.indexOf(name)
            if (index >= 0) {
                delayChains[root] = DelayChain(binding.names.take(index) + chain, maxOf(binding.revision, revision))
            }
        }
        adapters.forEach { adapter ->
            adapter.states.forEachIndexed { index, state ->
                val offset = state.proxy.delayChain.indexOf(name)
                if (offset >= 0) {
                    state.proxy.delayChain = state.proxy.delayChain.take(offset) + chain
                    state.delayState = delayStateFor(state.proxy.delayChain)
                    adapter.notifyItemChanged(index)
                }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProxyPageFactory.Holder {
        val holder = factory.newInstance()

        val toolbarHeight = config.context.getPixels(R.dimen.toolbar_height)
        val tabHeight = config.context.getPixels(R.dimen.tab_layout_height)

        holder.recyclerView.bindInsets(surface, toolbarHeight + tabHeight)
        holder.recyclerView.addScrolledToBottomObserver { view, bottom ->
            val position = view.position
            val state = states[position]

            if (state.bottom != bottom) {
                state.bottom = bottom

                stateChanged(position)
            }
        }

        return holder
    }

    override fun onBindViewHolder(holder: ProxyPageFactory.Holder, position: Int) {
        val adapter = adapters[position]

        states[position].bottom = false

        holder.recyclerView.apply {
            this.position = position
            this.swapAdapter(adapter, false)
        }
    }

    override fun getItemCount(): Int {
        return adapters.size
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        this.parent = recyclerView

        recyclerView.isFocusable = false
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        this.parent = null
    }


    private var RecyclerView.position: Int
        get() {
            return tag as? Int ?: -1
        }
        set(value) {
            tag = value
        }
}
