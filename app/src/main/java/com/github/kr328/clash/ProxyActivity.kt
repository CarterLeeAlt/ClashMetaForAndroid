package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.Clash
import android.os.RemoteException
import com.github.kr328.clash.core.model.ProxyDelayCompletion
import com.github.kr328.clash.core.model.ProxyDelayResult
import com.github.kr328.clash.core.model.ProxyDelayStatus
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.service.remote.IProxyDelayObserver
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class ProxyActivity : BaseActivity<ProxyDesign>() {
    override suspend fun main() {
        val mode = withClash { queryOverride(Clash.OverrideSlot.Session).mode }
        val names = withClash { queryProxyGroupNames(uiStore.proxyExcludeNotSelectable) }
        val states = List(names.size) { ProxyState("?") }
        val unorderedStates = names.indices.map { names[it] to states[it] }.toMap()
        val reloadLock = Semaphore(10)
        val delayJobs = arrayOfNulls<Job>(names.size)
        val delayRuns = arrayOfNulls<Any>(names.size)
        val delayVersions = LongArray(names.size)
        var generation = 0L

        val design = ProxyDesign(
            this,
            mode,
            names,
            uiStore
        )

        setContentDesign(design)

        fun cancelDelayTests() {
            generation++
            delayJobs.forEachIndexed { index, job ->
                job?.cancel()
                delayJobs[index] = null
                delayRuns[index] = null
                design.finishDelayTest(index, ProxyDelayStatus.Untested)
            }
            design.resetDelayResults()
        }

        design.requests.send(ProxyDesign.Request.ReloadAll)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ProfileLoaded, Event.ServiceRecreated -> {
                            cancelDelayTests()
                            val newNames = withClash {
                                queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                            }

                            if (newNames != names) {
                                startActivity(ProxyActivity::class.intent)

                                finish()
                            } else {
                                design.requests.send(ProxyDesign.Request.ReloadAll)
                            }
                        }
                        Event.ClashStop -> cancelDelayTests()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        ProxyDesign.Request.ReLaunch -> {
                            cancelDelayTests()
                            startActivity(ProxyActivity::class.intent)

                            finish()
                        }
                        ProxyDesign.Request.ReloadAll -> {
                            names.indices.forEach { idx ->
                                design.requests.trySend(ProxyDesign.Request.Reload(idx))
                            }
                        }
                        is ProxyDesign.Request.Reload -> {
                            val expectedGeneration = generation
                            val expectedRun = delayRuns[it.index]
                            val expectedVersion = delayVersions[it.index]
                            val queryRevision = design.beginDelayQuery()
                            launch {
                                val group = reloadLock.withPermit {
                                    withClash {
                                        queryProxyGroup(names[it.index], uiStore.proxySort)
                                    }
                                }
                                if (generation != expectedGeneration || delayVersions[it.index] != expectedVersion ||
                                    expectedRun != null || delayRuns[it.index] != null) return@launch
                                val state = states[it.index]

                                design.updateGroup(
                                    it.index,
                                    names[it.index],
                                    group,
                                    state,
                                    unorderedStates,
                                    queryRevision
                                )
                            }
                        }
                        is ProxyDesign.Request.Select -> {
                            val selected = withClash {
                                patchSelector(names[it.index], it.name)
                            }
                            if (selected) {
                                delayVersions[it.index]++
                                states[it.index].now = it.name
                                design.selectDelayTarget(names[it.index], it.name)
                            } else {
                                design.showExceptionToast(getString(com.github.kr328.clash.design.R.string.proxy_selection_failed, it.name))
                            }
                        }
                        is ProxyDesign.Request.UrlTest -> {
                            val index = it.index
                            val expectedGeneration = generation
                            val run = Any()
                            delayJobs[index]?.cancel()
                            val expectedVersion = ++delayVersions[index]
                            delayRuns[index] = run
                            delayJobs[index] = launch {
                                var pendingStatus = ProxyDelayStatus.Failure
                                try {
                                    val queryRevision = design.beginDelayQuery()
                                    val group = withClash {
                                        queryProxyGroup(names[index], uiStore.proxySort)
                                    }
                                    if (generation != expectedGeneration || delayRuns[index] !== run || delayVersions[index] != expectedVersion) return@launch
                                    design.updateGroup(index, names[index], group, states[index], unorderedStates, queryRevision)
                                    design.beginDelayTest(index)
                                    coroutineScope {
                                        val updates = Channel<ProxyDelayResult>(Channel.UNLIMITED)
                                        val request = launch {
                                            try {
                                                val completion = withClash {
                                                    testProxyGroup(names[index], IProxyDelayObserver { result ->
                                                        updates.trySend(result).isSuccess
                                                    })
                                                }
                                                when (completion.status) {
                                                    ProxyDelayCompletion.Status.Completed -> Unit
                                                    ProxyDelayCompletion.Status.Cancelled -> pendingStatus = ProxyDelayStatus.Untested
                                                    ProxyDelayCompletion.Status.Failed -> {
                                                        if (generation == expectedGeneration && delayRuns[index] === run) {
                                                            design.showExceptionToast(requireNotNull(completion.error))
                                                        }
                                                    }
                                                }
                                            } finally {
                                                updates.close()
                                            }
                                        }
                                        try {
                                            for (result in updates) {
                                                if (generation == expectedGeneration && delayRuns[index] === run) {
                                                    design.updateDelayResult(index, result)
                                                }
                                            }
                                        } finally {
                                            updates.cancel()
                                            request.cancel()
                                        }
                                    }
                                } catch (error: CancellationException) {
                                    pendingStatus = ProxyDelayStatus.Untested
                                    throw error
                                } catch (error: RemoteException) {
                                    pendingStatus = ProxyDelayStatus.Untested
                                    if (generation == expectedGeneration && delayRuns[index] === run) {
                                        design.showExceptionToast(error)
                                    }
                                } finally {
                                    if (generation == expectedGeneration && delayRuns[index] === run) {
                                        design.finishDelayTest(index, pendingStatus)
                                        delayRuns[index] = null
                                        delayJobs[index] = null
                                        design.requests.trySend(ProxyDesign.Request.ReloadAll)
                                    }
                                }
                            }
                        }
                        is ProxyDesign.Request.PatchMode -> {
                            design.showModeSwitchTips()

                            withClash {
                                val o = queryOverride(Clash.OverrideSlot.Session)

                                o.mode = it.mode

                                patchOverride(Clash.OverrideSlot.Session, o)
                            }
                        }
                    }
                }
            }
        }
    }
}
