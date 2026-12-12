package com.offgrid.mesh.net

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.offgrid.mesh.crypto.DeviceIdentity
import com.offgrid.mesh.crypto.toHex
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

object BleConst {
    val SERVICE: UUID = UUID.fromString("7f1c0a10-4d6e-4b1a-9c55-0f6d3a7b9e01")
    val RX: UUID = UUID.fromString("7f1c0a10-4d6e-4b1a-9c55-0f6d3a7b9e02")   // المركزي يكتب هنا
    val TX: UUID = UUID.fromString("7f1c0a10-4d6e-4b1a-9c55-0f6d3a7b9e03")   // المحيطي يُشعِر من هنا
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

/**
 * وصلة فوق GATT: تتصرف كتدفق بايتات. الإرسال يُجزَّأ تلقائياً إلى أجزاء بحجم (MTU-3)
 * وهذا ما يقسّم حزم المصافحة الكبيرة (≈10KB لكل رسالة مصافحة) عبر القناة الضيقة.
 * الاستلام يعيد تجميع الأجزاء بالترتيب (GATT مرتّب) ويقدّمها كتدفق للجلسة.
 */
class BleLink(private val label: String, private val sender: (ByteArray) -> Boolean) : Link {
    override val kind = LinkKind.BLE
    override var readTimeoutMs = 0
    override val remoteLabel get() = label
    @Volatile var mtuPayload = 20
    @Volatile private var closed = false
    var onClose: (() -> Unit)? = null
    private val queue = LinkedBlockingQueue<ByteArray>()

    fun push(b: ByteArray) { queue.offer(b) }

    override val input: InputStream = object : InputStream() {
        private var cur = ByteArray(0)
        private var pos = 0
        private fun fill(): Boolean {
            while (pos >= cur.size) {
                if (closed && queue.isEmpty()) return false
                val n = queue.poll(if (readTimeoutMs > 0) readTimeoutMs.toLong() else 500L, TimeUnit.MILLISECONDS)
                if (n == null) { if (readTimeoutMs > 0) throw SocketTimeoutException("ble read"); continue }
                cur = n; pos = 0
            }
            return true
        }
        override fun read(): Int = if (!fill()) -1 else cur[pos++].toInt() and 0xff
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!fill()) return -1
            val n = minOf(len, cur.size - pos)
            System.arraycopy(cur, pos, b, off, n); pos += n
            return n
        }
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            var i = off
            while (i < off + len) {
                val n = minOf(mtuPayload, off + len - i)
                if (closed || !sender(b.copyOfRange(i, i + n))) throw IOException("ble send failed")
                i += n
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        queue.offer(ByteArray(0))
        onClose?.invoke()
    }
}

/** BLE: إعلان + مسح للاكتشاف، وخادم/عميل GATT للرسائل الخفيفة. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleTransport(
    private val context: Context,
    private val me: DeviceIdentity,
    private val onLink: (Link, Boolean) -> Unit,
    private val onSeen: (address: String, idPrefixHex: String, rssi: Int) -> Unit,
) {
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter get() = manager?.adapter
    private var server: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private val serverLinks = ConcurrentHashMap<String, BleLink>()
    private val serverMtu = ConcurrentHashMap<String, Int>()
    private val clientLinks = ConcurrentHashMap<String, BleLink>()
    private val clientGatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val clientMtu = ConcurrentHashMap<String, Int>()
    private val notifySem = Semaphore(0)
    private val writeSem = Semaphore(0)
    @Volatile private var writeOk = true
    private val myPrefix = me.id.copyOf(8)
    private var scanning = false
    private var advertising = false

    fun start() {
        val a = adapter ?: return
        if (!a.isEnabled) return
        startServer(); startAdvertising(); startScan()
    }

    fun stop() {
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
        try { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCb) } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        clientGatts.values.forEach { try { it.close() } catch (_: Exception) {} }
        scanning = false; advertising = false; server = null
    }

    // ------------------------------------------------------------ GATT server (peripheral)
    private fun startServer() {
        if (server != null) return
        val srv = manager?.openGattServer(context, serverCb) ?: return
        val svc = BluetoothGattService(BleConst.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(BleConst.RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        val tx = BluetoothGattCharacteristic(BleConst.TX,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        tx.addDescriptor(BluetoothGattDescriptor(BleConst.CCCD,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        svc.addCharacteristic(rx); svc.addCharacteristic(tx)
        srv.addService(svc)
        txChar = tx; server = srv
    }

    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                serverLinks.remove(device.address)?.close(); serverMtu.remove(device.address)
            }
        }
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            serverMtu[device.address] = mtu
            serverLinks[device.address]?.mtuPayload = (mtu - 3).coerceAtLeast(20)
        }
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (characteristic.uuid == BleConst.RX) serverLinks[device.address]?.push(value)
            if (responseNeeded) server?.sendResponse(device, requestId, android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset, value)
        }
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (responseNeeded) server?.sendResponse(device, requestId, android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset, value)
            if (descriptor.uuid == BleConst.CCCD && !serverLinks.containsKey(device.address)) {
                val link = BleLink("ble:${device.address}") { data -> notifyPeer(device, data) }
                link.mtuPayload = ((serverMtu[device.address] ?: 23) - 3).coerceAtLeast(20)
                serverLinks[device.address] = link
                onLink(link, false)
            }
        }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) { notifySem.release() }
    }

    private fun notifyPeer(device: BluetoothDevice, data: ByteArray): Boolean = synchronized(notifySem) {
        val tx = txChar ?: return false
        val srv = server ?: return false
        notifySem.drainPermits()
        tx.value = data
        if (!srv.notifyCharacteristicChanged(device, tx, false)) return false
        notifySem.tryAcquire(3, TimeUnit.SECONDS)
    }

    // ------------------------------------------------------------ advertising / scanning
    private fun startAdvertising() {
        if (advertising) return
        val adv = adapter?.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true).setTimeout(0).build()
        val data = AdvertiseData.Builder().setIncludeDeviceName(false)
            .addServiceData(ParcelUuid(BleConst.SERVICE), myPrefix).build()
        adv.startAdvertising(settings, data, advCb)
        advertising = true
    }

    private val advCb = object : AdvertiseCallback() {}

    private fun startScan() {
        if (scanning) return
        val sc = adapter?.bluetoothLeScanner ?: return
        sc.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), scanCb)
        scanning = true
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.scanRecord?.getServiceData(ParcelUuid(BleConst.SERVICE)) ?: return
            if (d.size < 8) return
            val prefix = d.copyOf(8)
            if (prefix.contentEquals(myPrefix)) return
            onSeen(result.device.address, prefix.toHex(), result.rssi)
        }
    }

    // ------------------------------------------------------------ GATT client (central)
    fun connect(address: String) {
        val a = adapter ?: return
        if (clientLinks.containsKey(address) || clientGatts.containsKey(address)) return
        val dev = try { a.getRemoteDevice(address) } catch (e: Exception) { return }
        clientGatts[address] = dev.connectGatt(context, false, clientCb, BluetoothDevice.TRANSPORT_LE)
    }

    private val clientCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val addr = gatt.device.address
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (!gatt.requestMtu(247)) gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                clientLinks.remove(addr)?.close(); clientGatts.remove(addr); clientMtu.remove(addr)
                gatt.close()
            }
        }
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            clientMtu[gatt.device.address] = mtu
            gatt.discoverServices()
        }
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val tx = gatt.getService(BleConst.SERVICE)?.getCharacteristic(BleConst.TX)
            val cccd = tx?.getDescriptor(BleConst.CCCD)
            if (tx == null || cccd == null) { gatt.disconnect(); return }
            gatt.setCharacteristicNotification(tx, true)
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt.writeDescriptor(cccd)
        }
        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val addr = gatt.device.address
            val rx = gatt.getService(BleConst.SERVICE)?.getCharacteristic(BleConst.RX) ?: return
            if (clientLinks.containsKey(addr)) return
            val link = BleLink("ble:$addr") { data -> writeChunk(gatt, rx, data) }
            link.mtuPayload = ((clientMtu[addr] ?: 23) - 3).coerceAtLeast(20)
            link.onClose = { try { gatt.disconnect() } catch (_: Exception) {} }
            clientLinks[addr] = link
            onLink(link, true)
        }
        override fun onCharacteristicWrite(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeOk = status == BluetoothGatt.GATT_SUCCESS; writeSem.release()
        }
        // Android 13+
        override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            clientLinks[gatt.device.address]?.push(value)
        }
        // Android 10–12
        override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) clientLinks[gatt.device.address]?.push(c.value)
        }
    }

    private fun writeChunk(gatt: BluetoothGatt, rx: BluetoothGattCharacteristic, data: ByteArray): Boolean =
        synchronized(writeSem) {
            writeSem.drainPermits()
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            rx.value = data
            if (!gatt.writeCharacteristic(rx)) return false
            writeSem.tryAcquire(5, TimeUnit.SECONDS) && writeOk
        }
}
