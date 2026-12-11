@file:Suppress("MissingPermission")
package lane

import android.bluetooth.*
import android.bluetooth.le.*
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch

// Web Bluetooth only exposes GATT, not the L2CAP socket used by installed clients.
// Publish a random service just for the lifetime of the browser QR.
class BrowserGatt(private val phone: Phone, private val link: BrowserLink) : BluetoothGattServerCallback(), Closeable {
    private val uuid = UUID.randomUUID()
    private val characteristic = UUID.fromString("52732000-371d-4099-a5d2-31b5a1967da3")
    private val ready = CountDownLatch(1)
    private val manager = phone.app.getSystemService(BluetoothManager::class.java)
    private val advertiser = checkNotNull(manager.adapter.bluetoothLeAdvertiser)
    private val server = checkNotNull(manager.openGattServer(phone.app,this))
    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) { available = true; ready.countDown() }
        override fun onStartFailure(errorCode: Int) { ready.countDown() }
    }
    private var available = false
    private val input = ByteArrayOutputStream()
    private var peer: BluetoothDevice? = null
    private var busy = false
    private var result: ByteArray? = null
    private var offset = 0
    private var packet = 19
    private var failed = false
    fun start(): Pair<String,Closeable>? {
        try {
            val s = BluetoothGattService(uuid,BluetoothGattService.SERVICE_TYPE_PRIMARY)
            s.addCharacteristic(BluetoothGattCharacteristic(characteristic,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE))
            if (server.addService(s) && ready.await(3500,TimeUnit.MILLISECONDS) && available) return uuid.toString() to this
        } catch (_: Exception) {}
        close()
        return null
    }
    override fun onServiceAdded(status: Int, service: BluetoothGattService) {
        if (status != BluetoothGatt.GATT_SUCCESS) { ready.countDown(); return }
        runCatching {
            advertiser.startAdvertising(AdvertiseSettings.Builder().setConnectable(true).setTimeout(120000).build(),
                AdvertiseData.Builder().addServiceUuid(ParcelUuid(uuid)).build(),callback)
        }.onFailure { ready.countDown() }
    }
    @Synchronized override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
        if (peer == null || peer == device) { peer = device; packet = (mtu-4).coerceIn(19,480) }
    }
    @Synchronized override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
        if (peer == device && newState == BluetoothProfile.STATE_DISCONNECTED && !busy) {
            peer = null; input.reset(); result = null; offset = 0; packet = 19; failed = false
        }
    }
    @Synchronized override fun onCharacteristicWriteRequest(d: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic,
        prepared: Boolean, response: Boolean, at: Int, data: ByteArray) {
        if (c.uuid != characteristic || prepared || at != 0 || (peer != null && peer != d) || busy ||
            result != null || data.size !in 2..(packet+1) || data[0].toInt() !in 0..1 || input.size()+data.size > 65536) {
            if (response) server.sendResponse(d,id,BluetoothGatt.GATT_FAILURE,0,null)
            return
        }
        peer = d
        input.write(data,1,data.size-1)
        if (response) server.sendResponse(d,id,BluetoothGatt.GATT_SUCCESS,0,null)
        if (data[0].toInt() == 1) {
            busy = true
            val request = input.toByteArray()
            input.reset()
            phone.engine.scope.launch {
                val reply = runCatching { link.exchange(request,true) }.getOrNull()
                synchronized(this@BrowserGatt) {
                    result = reply
                    failed = reply == null || reply.size > 65536
                    busy = false
                }
            }
        }
    }
    @Synchronized override fun onCharacteristicReadRequest(d: BluetoothDevice, id: Int, at: Int, c: BluetoothGattCharacteristic) {
        if (c.uuid != characteristic || at != 0 || (peer != null && peer != d)) {
            server.sendResponse(d,id,BluetoothGatt.GATT_FAILURE,0,null); return
        }
        peer = d
        val output = result
        val bytes = when {
            failed -> byteArrayOf(4)
            busy -> byteArrayOf(2)
            output == null -> byteArrayOf(3,(packet shr 8).toByte(),packet.toByte())
            else -> {
                val end = minOf(output.size,offset+packet)
                val last = end == output.size
                val frame = byteArrayOf(if (last) 1 else 0) + output.copyOfRange(offset,end)
                offset = if (last) 0 else end
                if (last) result = null
                frame
            }
        }
        server.sendResponse(d,id,BluetoothGatt.GATT_SUCCESS,0,bytes)
    }
    override fun close() {
        runCatching { advertiser.stopAdvertising(callback) }
        runCatching { server.close() }
    }
}
