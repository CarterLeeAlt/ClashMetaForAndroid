package com.github.kr328.clash.store

import android.content.Context
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider

class AppStore(context: Context) {
    private val store = Store(
        context
            .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .asStoreProvider()
    )

    var updatedAt: Long by store.long(
        key = "updated_at",
        defaultValue = -1,
    )

    var lastExitReportedAt: Long by store.long(key = "last_exit_reported_at", defaultValue = 0)
    var lastStopReported: String by store.string(key = "last_stop_reported", defaultValue = "")

    companion object {
        private const val FILE_NAME = "app"
    }
}
