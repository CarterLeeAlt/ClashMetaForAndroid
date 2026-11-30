package com.github.kr328.clash.core.bridge

import androidx.annotation.Keep

@Keep
fun interface ProxyDelayCallback {
    fun report(resultJson: String): Boolean
}
