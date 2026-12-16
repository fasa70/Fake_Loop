package com.fasa2333.fakeloop

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import java.util.Collections
import java.util.UUID

private const val TAG = "BlePeripheralManager"
private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

/** 把十六进制字符串（可含空白）转成字节数组。 */
internal fun hexStringToByteArray(s: String): ByteArray {
    val cleaned = s.filterNot { it.isWhitespace() }
    require(cleaned.length % 2 == 0) { "hex string length must be even, got ${cleaned.length}" }
    val data = ByteArray(cleaned.length / 2)
    var i = 0
    while (i < cleaned.length) {
        data[i / 2] = ((Character.digit(cleaned[i], 16) shl 4) + Character.digit(cleaned[i + 1], 16)).toByte()
        i += 2
    }
    return data
}

class BlePeripheralManager(private val context: Context) {
    private val bluetoothManager: BluetoothManager? = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private var advertiser: BluetoothLeAdvertiser? = bluetoothAdapter?.bluetoothLeAdvertiser
    private var gattServer: BluetoothGattServer? = null

    // Track whether we are currently advertising to prevent duplicate starts
    @Volatile
    private var advertisingActive: Boolean = false

    /** 广播状态回调：active=true 表示广播中；active=false 时 error 为失败原因，null 表示正常停止 */
    var onAdvertisingChanged: ((active: Boolean, error: String?) -> Unit)? = null

    /** 已连接（GATT 连接）设备数量变化回调 */
    var onConnectionCountChanged: ((count: Int) -> Unit)? = null

    // UUIDs for the service and characteristics (using 16-bit FFF0/FFF1/FFF2 expanded to 128-bit)
    private val SERVICE_UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    private val CHAR_NOTIFY_UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    private val CHAR_RW_UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")

    private val subscribedDevices = Collections.synchronizedSet(mutableSetOf<BluetoothDevice>())
    private val connectedDevices = Collections.synchronizedSet(mutableSetOf<BluetoothDevice>())

    fun isAdvertising(): Boolean = advertisingActive

    private fun fail(reason: String) {
        Log.e(TAG, "startPeripheral failed: $reason")
        advertisingActive = false
        onAdvertisingChanged?.invoke(false, reason)
    }

    @SuppressLint("MissingPermission")
    fun startPeripheral() {
        // Prevent duplicate peripheral/start calls if already advertising
        if (advertisingActive) {
            Log.i(TAG, "startPeripheral called but advertising already active; ignoring")
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null) {
            fail("设备没有蓝牙模块")
            return
        }
        if (!adapter.isEnabled) {
            fail("蓝牙未开启，请先打开蓝牙")
            return
        }
        if (!adapter.isMultipleAdvertisementSupported) {
            fail("此手机不支持 BLE 外设广播模式")
            return
        }

        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            fail("此手机不支持 BLE 广播")
            return
        }

        if (!startGattServer()) return
        startAdvertising()
    }

    @SuppressLint("MissingPermission")
    fun stopPeripheral() {
        stopAdvertising()
        stopGattServer()
        onAdvertisingChanged?.invoke(false, null)
    }

    @SuppressLint("MissingPermission")
    private fun startGattServer(): Boolean {
        // If GATT server is already open, don't recreate it
        if (gattServer != null) {
            Log.i(TAG, "GATT server already started; skipping startGattServer")
            return true
        }
        val manager = bluetoothManager
        if (manager == null) {
            fail("无法获取蓝牙服务")
            return false
        }
        gattServer = manager.openGattServer(context, gattServerCallback)
        if (gattServer == null) {
            fail("无法打开 GATT 服务器")
            return false
        }

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val charNotify = BluetoothGattCharacteristic(
            CHAR_NOTIFY_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        val cccd = BluetoothGattDescriptor(
            UUID.fromString(CCCD_UUID),
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        charNotify.addDescriptor(cccd)

        val charRw = BluetoothGattCharacteristic(
            CHAR_RW_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        service.addCharacteristic(charNotify)
        service.addCharacteristic(charRw)

        gattServer?.clearServices()
        gattServer?.addService(service)
        Log.i(TAG, "GATT server started with service fff0 and characteristics fff1/fff2")
        return true
    }

    @SuppressLint("MissingPermission")
    private fun stopGattServer() {
        gattServer?.close()
        gattServer = null
        subscribedDevices.clear()
        connectedDevices.clear()
        onConnectionCountChanged?.invoke(0)
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        advertiser ?: return

        // Guard: do not start advertising if already active
        if (advertisingActive) {
            Log.i(TAG, "startAdvertising called but advertisingActive=true; skipping")
            return
        }

        // Mark advertising as in-progress to prevent duplicate start attempts while the stack begins advertising
        advertisingActive = true

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // The requested raw packet (hex):
        // 02 01 02 0B 09 4C 52 30 32 39 34 32 39 42 44 0B FF EE 00 4C 4F 4F 50 00 02 00 0C 03 03 F0 FF
        // We will include the device name (0x09), set manufacturer data with company id 0x00EE and payload
        // matching the original manufacturer payload (4C 4F 4F 50 00 02 0x00), and add the 16-bit service UUID 0xFFF0.

        val advertiseDataBuilder = AdvertiseData.Builder()
        advertiseDataBuilder.setIncludeDeviceName(true)

        // Original manufacturer AD in the provided packet uses company id 0x00EE and payload bytes:
        // 4C 4F 4F 50 00 02 00  (ASCII "L O O P" + 0x00 0x02 0x00)
        val manufPayload = hexStringToByteArray("4C4F4F50000200")
        val companyId = 0x00EE
        advertiseDataBuilder.addManufacturerData(companyId, manufPayload)

        // Also add the 16-bit service UUID 0xFFF0 so GATT clients can discover the service from advertisement
        advertiseDataBuilder.addServiceUuid(ParcelUuid(SERVICE_UUID))

        val advertiseData = advertiseDataBuilder.build()

        try {
            advertiser?.startAdvertising(settings, advertiseData, advertiseCallback)
            Log.i(TAG, "Started advertising (build attempt compatible with Android AdvertiseData)")
        } catch (ex: Exception) {
            fail("启动广播异常：${ex.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertising() {
        advertiser?.stopAdvertising(advertiseCallback)
        advertisingActive = false
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            super.onStartSuccess(settingsInEffect)
            advertisingActive = true
            Log.i(TAG, "Advertise start success: $settingsInEffect")
            onAdvertisingChanged?.invoke(true, null)
        }

        override fun onStartFailure(errorCode: Int) {
            super.onStartFailure(errorCode)
            advertisingActive = false
            val reason = when (errorCode) {
                AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "广播数据超过长度限制"
                AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "广播实例过多"
                AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "广播已启动"
                AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "蓝牙内部错误"
                AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "此手机不支持 BLE 外设广播"
                else -> "未知错误($errorCode)"
            }
            Log.e(TAG, "Advertise start failed: $errorCode ($reason)")
            onAdvertisingChanged?.invoke(false, reason)
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            super.onConnectionStateChange(device, status, newState)
            Log.i(TAG, "GATT connection state changed: ${device.address} -> $newState (status=$status)")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> connectedDevices.add(device)
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectedDevices.remove(device)
                    subscribedDevices.remove(device)
                }
            }
            onConnectionCountChanged?.invoke(connectedDevices.size)
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(device: BluetoothDevice?, requestId: Int, descriptor: BluetoothGattDescriptor?, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            super.onDescriptorWriteRequest(device, requestId, descriptor, preparedWrite, responseNeeded, offset, value)
            if (descriptor?.uuid?.toString()?.equals(CCCD_UUID, ignoreCase = true) == true && device != null) {
                val enabled = value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true ||
                        value?.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == true
                if (enabled) {
                    subscribedDevices.add(device)
                    Log.i(TAG, "Device subscribed for notifications: ${device.address}")
                } else {
                    subscribedDevices.remove(device)
                    Log.i(TAG, "Device unsubscribed for notifications: ${device.address}")
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            } else {
                if (responseNeeded && device != null) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(device: BluetoothDevice?, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic?) {
            super.onCharacteristicReadRequest(device, requestId, offset, characteristic)
            if (device == null || characteristic == null) return
            val full = characteristic.value ?: byteArrayOf(0x00)
            if (offset > full.size) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            val value = if (offset == 0) full else full.copyOfRange(offset, full.size)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(device: BluetoothDevice?, requestId: Int, characteristic: BluetoothGattCharacteristic?, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            super.onCharacteristicWriteRequest(device, requestId, characteristic, preparedWrite, responseNeeded, offset, value)
            if (device == null || characteristic == null) return
            Log.i(TAG, "Write to characteristic ${characteristic.uuid} from ${device.address}, value=${value?.joinToString(",")}")
            // Store the value in the characteristic
            if (value != null) {
                characteristic.value = value
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun notifySubscribers(data: ByteArray) {
        val server = gattServer ?: run {
            Log.e(TAG, "GATT server not started when notifying")
            return
        }
        val char = server.getService(SERVICE_UUID)?.getCharacteristic(CHAR_NOTIFY_UUID) ?: run {
            Log.e(TAG, "Notify characteristic not found")
            return
        }
        val devicesCopy = synchronized(subscribedDevices) { subscribedDevices.toList() }
        if (devicesCopy.isEmpty()) {
            Log.i(TAG, "No subscribers, skip notify")
            return
        }
        for (device in devicesCopy) {
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13+ 使用带 value 参数的新重载
                server.notifyCharacteristicChanged(device, char, false, data)
            } else {
                @Suppress("DEPRECATION")
                run {
                    char.value = data
                    server.notifyCharacteristicChanged(device, char, false)
                }
            }
            Log.i(TAG, "Notified ${device.address} ok=$ok")
        }
    }
}
