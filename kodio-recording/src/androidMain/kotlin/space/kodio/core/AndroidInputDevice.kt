package space.kodio.core

import android.media.AudioDeviceInfo

internal fun AudioDeviceInfo.toInputDevice(): AudioDevice.Input = AudioDevice.Input(
    id = this.id.toString(),
    name = this.productName.toString() + " (${getTypeName(type)})",
    formatSupport = AudioFormatSupport.Unknown // Android doesn't have a simple query API for this
)
