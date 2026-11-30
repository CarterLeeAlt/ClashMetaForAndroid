package com.github.kr328.clash.core.bridge

import androidx.annotation.Keep

@Keep
interface ProxyDelayCallback {
    fun report(resultJson: String): Boolean
    fun complete(resultJson: String)
}
