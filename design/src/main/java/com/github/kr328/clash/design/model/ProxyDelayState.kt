package com.github.kr328.clash.design.model

import com.github.kr328.clash.core.model.ProxyDelayStatus

class ProxyDelayState(
    var delay: Int,
    var status: ProxyDelayStatus,
    internal var revision: Long,
)
