package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.Serializable

@Serializable
data class ProxyDelayCompletion(val status: Status, val error: String?) : Parcelable {
    @Serializable
    enum class Status { Completed, Cancelled, Failed }

    override fun writeToParcel(parcel: Parcel, flags: Int) =
        Parcelizer.encodeToParcel(serializer(), parcel, this)

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<ProxyDelayCompletion> {
        override fun createFromParcel(parcel: Parcel): ProxyDelayCompletion =
            Parcelizer.decodeFromParcel(serializer(), parcel)

        override fun newArray(size: Int): Array<ProxyDelayCompletion?> = arrayOfNulls(size)
    }
}
