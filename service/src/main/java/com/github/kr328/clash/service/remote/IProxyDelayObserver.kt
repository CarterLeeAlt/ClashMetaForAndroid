package com.github.kr328.clash.service.remote

import com.github.kr328.clash.core.model.ProxyDelayResult
import com.github.kr328.kaidl.BinderInterface

@BinderInterface
fun interface IProxyDelayObserver {
    fun updateResult(result: ProxyDelayResult): Boolean
}
