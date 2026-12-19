package app.myzel394.alibi.ui.utils

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

val ALLOWED_MICROPHONE_TYPES: Set<Int> = buildSet {
    add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
    add(AudioDeviceInfo.TYPE_USB_DEVICE)
    add(AudioDeviceInfo.TYPE_USB_ACCESSORY)
    add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
    add(AudioDeviceInfo.TYPE_IP)
    add(AudioDeviceInfo.TYPE_DOCK)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        add(AudioDeviceInfo.TYPE_DOCK_ANALOG)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(AudioDeviceInfo.TYPE_BLE_HEADSET)
        add(AudioDeviceInfo.TYPE_REMOTE_SUBMIX)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
    }
}

data class MicrophoneInfo(
    val deviceInfo: AudioDeviceInfo,
) {
    val name: String
        get() = deviceInfo.productName.toString()

    val type: MicrophoneType
        get() = when (deviceInfo.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> MicrophoneType.BLUETOOTH
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> MicrophoneType.WIRED
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> MicrophoneType.PHONE
            else -> MicrophoneType.OTHER
        }

    companion object {
        fun fromDeviceInfo(deviceInfo: AudioDeviceInfo): MicrophoneInfo {
            return MicrophoneInfo(deviceInfo)
        }

        fun fetchDeviceMicrophones(context: Context): List<MicrophoneInfo> {
            return try {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE)!! as AudioManager
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.availableCommunicationDevices.map(::fromDeviceInfo)
                } else {
                    audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).map(::fromDeviceInfo)
                }
            } catch (error: Exception) {
                Log.e("MicrophoneInfo", "Failed to fetch device microphones", error)

                emptyList()
            }
        }

        /// Filter microphones to only show normal ones
        fun filterMicrophones(microphones: List<MicrophoneInfo>): List<MicrophoneInfo> {
            return microphones.filter {
                it.deviceInfo.isSource && (
                        ALLOWED_MICROPHONE_TYPES.contains(it.deviceInfo.type) ||
                                // `type` doesn't seem to be reliably as its sometimes -2147483644 even
                                // for valid microphones
                                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                                        it.deviceInfo.type == -2147483644 &&
                                        BluetoothAdapter.checkBluetoothAddress(it.deviceInfo.address) &&
                                        it.deviceInfo.productName.isNotBlank()
                                        )
                        )
            }
        }
    }


    enum class MicrophoneType {
        BLUETOOTH,
        WIRED,
        PHONE,
        OTHER,
    }
}