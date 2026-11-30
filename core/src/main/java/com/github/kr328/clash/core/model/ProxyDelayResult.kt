package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.Serializable

@Serializable
enum class ProxyDelayStatus {
    Untested, Testing, Success, Failure, Timeout, NotApplicable
}

@Serializable
data class ProxyDelayResult(
    val name: String,
    val url: String,
    val delay: Int,
    val durationMillis: Long,
    val status: ProxyDelayStatus,
    val error: String?
) : Parcelable {
    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<ProxyDelayResult> {
        override fun createFromParcel(parcel: Parcel): ProxyDelayResult =
            Parcelizer.decodeFromParcel(serializer(), parcel)

        override fun newArray(size: Int): Array<ProxyDelayResult?> = arrayOfNulls(size)
    }
}
