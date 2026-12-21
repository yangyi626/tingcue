// SPDX-License-Identifier: AGPL-3.0-only
@file:Suppress("DEPRECATION")

package io.tingcue.lite

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Each session owns exactly one scan, GATT client and bounded packet queue. */
@SuppressLint("MissingPermission")
internal class BeanInput(private val context: Context, private val stopped: () -> Boolean) {
    private val service = UUID.fromString("c3400001-d137-45af-98d7-54fa16d21a65")
    private val control = UUID.fromString("c3400002-d137-45af-98d7-54fa16d21a65")
    private val recovery = UUID.fromString("c3400004-d137-45af-98d7-54fa16d21a65")
    private var effectiveMtu = 0
    private val audio = UUID.fromString("c3400003-d137-45af-98d7-54fa16d21a65")
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private enum class Stage {
        SCAN,
        CONNECT,
        DISCOVER,
        MTU,
        READ,
        SUBSCRIBE,
        START,
        AUDIO,
    }

    private class Event(
        val type: Stage,
        val data: ByteArray = byteArrayOf(),
        val at: Long = SystemClock.elapsedRealtime(),
    )

    private val queue = ArrayBlockingQueue<Event>(64)
    @Volatile private var problem: String? = null
    @Volatile private var device: BluetoothDevice? = null

    @Volatile private var rssi: Int? = null
    @Volatile private var rssiAt = 0L

    private fun signal(value: Int) {
        if (value in -127..-1) {
            rssi = value
            rssiAt = SystemClock.elapsedRealtime()
        }
    }

    private fun send(type: Stage, status: Int, data: ByteArray = byteArrayOf()) {
        if (status != 0) problem = "beanLost"
        else if (!queue.offer(Event(type, data.copyOf()))) problem = "beanLost"
    }

    private val scan =
        object : ScanCallback() {
            @Synchronized
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (
                    device == null &&
                        result.scanRecord?.serviceUuids?.contains(ParcelUuid(service)) == true
                ) {
                    signal(result.rssi)
                    device = result.device
                    send(Stage.SCAN, 0)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                problem = "beanScan"
            }
        }
    private val callback =
        object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != 0 || newState == BluetoothProfile.STATE_DISCONNECTED)
                    problem = "beanLost"
                else if (newState == BluetoothProfile.STATE_CONNECTED) send(Stage.CONNECT, 0)
            }

            override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) signal(rssi)
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) =
                send(Stage.DISCOVER, status)

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                effectiveMtu = mtu
                if (mtu < 187 || status != 0) problem = "beanMtu" else send(Stage.MTU, 0)
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                d: BluetoothGattDescriptor,
                status: Int,
            ) {
                if (d.uuid == cccd && d.characteristic.uuid == audio) send(Stage.SUBSCRIBE, status)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (c.uuid == control || c.uuid == recovery) send(Stage.START, status)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                if (c.uuid == control || c.uuid == recovery) send(Stage.READ, status, value)
            }

            @Deprecated("Pre-33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (c.uuid == control || c.uuid == recovery)
                    send(Stage.READ, status, c.value ?: byteArrayOf())
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                if (c.uuid == audio) send(Stage.AUDIO, 0, value)
            }

            @Deprecated("Pre-33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                c: BluetoothGattCharacteristic,
            ) {
                if (c.uuid == audio) send(Stage.AUDIO, 0, c.value ?: byteArrayOf())
            }
        }

    private class Cancelled : Exception()

    private fun await(stage: Stage, timeout: Long = 5000): Event {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!stopped()) {
            problem?.let { error(it) }
            if (SystemClock.elapsedRealtime() >= end)
                error(if (stage == Stage.SCAN) "beanScan" else "beanLost")
            val event = queue.poll(40, TimeUnit.MILLISECONDS) ?: continue
            if (event.type == stage) return event
            // Some Android stacks also report the initial link MTU unsolicited.
            if (event.type != Stage.MTU) error("beanProtocol")
        }
        throw Cancelled()
    }

    private fun find(): BluetoothDevice {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        check(adapter?.isEnabled == true) { "beanOff" }
        val scanner = adapter.bluetoothLeScanner ?: error("beanOff")
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(service)).build()
        val settings =
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(listOf(filter), settings, scan)
            await(Stage.SCAN, 8000)
            return device ?: error("beanScan")
        } finally {
            runCatching { scanner.stopScan(scan) }
        }
    }

    private fun subscribe(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        desc: BluetoothGattDescriptor,
    ) {
        check(gatt.setCharacteristicNotification(ch, true)) { "beanProtocol" }
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        check(
            if (Build.VERSION.SDK_INT >= 33) gatt.writeDescriptor(desc, enable) == 0
            else desc.setValue(enable) && gatt.writeDescriptor(desc)
        ) {
            "beanProtocol"
        }
        await(Stage.SUBSCRIBE)
        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
    }

    // Control writes and audio notifications can arrive in either order.
    private fun runRepair(
        gatt: BluetoothGatt,
        cmd: BluetoothGattCharacteristic,
        session: BeanRepair,
        channel: BeanRepairChannel,
        authenticated: () -> Unit,
    ) {
        var writing = false
        var sentAt = 0L
        var approved = false
        var closing = false
        var stops = 0
        var deadline = SystemClock.elapsedRealtime() + 2500
        var refresh = 0L
        fun sendCommand(op: Int) {
            val bytes = channel.command(op)
            val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            cmd.writeType = type
            check(
                if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(cmd, bytes, type) == 0
                else cmd.setValue(bytes) && gatt.writeCharacteristic(cmd)
            ) {
                "beanLost"
            }
            writing = true
            sentAt = SystemClock.elapsedRealtime()
        }
        if (stopped() || session.revoked) return
        sendCommand(if (session.started) 2 else 1)
        while (!session.ended) {
            val now = SystemClock.elapsedRealtime()
            if (session.revoked) {
                // Never renew on cancellation. Allow a pending GATT write to complete
                // so a connected peripheral can still receive PURGE.
                if (!writing) {
                    runCatching { sendCommand(5) }
                    return
                }
                if (now - sentAt > 1200 || problem != null) return
                if (queue.poll(15, TimeUnit.MILLISECONDS)?.type == Stage.START) writing = false
                continue
            }
            if (!closing && stopped()) {
                closing = true
                session.freeze()
                deadline = now + 3000
            }
            if (now >= deadline || writing && now - sentAt > 1200) error("beanLost")
            if (
                !writing &&
                    closing &&
                    (stops == 0 || (stops == 1 && channel.retryStop && now - sentAt >= 2200))
            ) {
                sendCommand(4)
                stops++
            } else if (!writing && !closing && approved && now - sentAt >= 500) {
                sendCommand(3)
            }
            val event = queue.poll(15, TimeUnit.MILLISECONDS)
            if (!closing && stopped()) {
                // A stop can arrive during the poll. Do not extend the accepted timeline.
                closing = true
                session.freeze()
                deadline = SystemClock.elapsedRealtime() + 3000
            }
            if (event == null) {
                problem?.let { error(it) }
                continue
            }
            when (event.type) {
                Stage.START -> writing = false
                Stage.MTU -> Unit
                Stage.AUDIO ->
                    if (
                        channel.receive(
                            event.data,
                            event.at,
                            rssi,
                            rssiAt,
                            stale = SystemClock.elapsedRealtime() - event.at > 250,
                        )
                    ) {
                        if (!approved && !closing) {
                            approved = true
                            authenticated()
                        }
                        if (!closing) {
                            deadline = event.at + 1500
                            if (!writing && event.at >= refresh && now - sentAt < 300) {
                                refresh = event.at + 2000
                                runCatching { gatt.readRemoteRssi() }
                            }
                        }
                    }
                else -> error("beanProtocol")
            }
        }
        // STOP turned off the mic. Disconnect also purges a sealed ring.
        if (!writing) runCatching { sendCommand(5) }
    }

    fun run(
        code: String,
        test: Boolean = false,
        gap: () -> Unit,
        monitor: BeanMonitor? = null,
        authenticated: () -> Unit = {},
        repair: BeanRepair? = null,
        emit: (ShortArray, Long) -> Unit,
    ) {
        try {
            if (stopped()) return
            val gatt =
                find().connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                    ?: error("beanLost")
            try {
                await(Stage.CONNECT, 8000)
                check(gatt.discoverServices()) { "beanProtocol" }
                await(Stage.DISCOVER)
                val s = gatt.getService(service) ?: error("beanProtocol")
                val cmd =
                    if (repair == null) s.getCharacteristic(control) ?: error("beanProtocol")
                    else s.getCharacteristic(recovery) ?: error("beanFirmware")
                val ch = s.getCharacteristic(audio) ?: error("beanProtocol")
                val desc = ch.getDescriptor(cccd) ?: error("beanProtocol")
                check(gatt.requestMtu(247)) { "beanMtu" }
                await(Stage.MTU)
                check(gatt.readCharacteristic(cmd)) { "beanProtocol" }
                val hello = await(Stage.READ).data
                if (repair != null) {
                    check(!test && effectiveMtu >= 192) { "beanMtu" }
                    val channel = BeanRepairChannel(code, hello, repair)
                    subscribe(gatt, ch, desc)
                    runRepair(gatt, cmd, repair, channel, authenticated)
                    return
                }
                val stream = BeanStream(code, hello, test)
                var first = true
                var refresh = 0L
                val output: (ShortArray, Long) -> Unit = { data, at ->
                    monitor?.level(data)
                    emit(data, at)
                }
                fun accept(event: Event): Boolean {
                    if (!stream.accept(event.data, event.at, gap, output)) return false
                    if (first) {
                        first = false
                        if (!stopped()) authenticated()
                    }
                    monitor?.frame(stream.missing, rssi, rssiAt, hello[13].toInt(), event.at)
                    return true
                }
                subscribe(gatt, ch, desc)
                if (stopped()) return
                val proof = stream.start()
                val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                cmd.writeType = type
                check(
                    if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(cmd, proof, type) == 0
                    else cmd.setValue(proof) && gatt.writeCharacteristic(cmd)
                ) {
                    "beanPair"
                }
                try {
                    await(Stage.START)
                    var deadline = SystemClock.elapsedRealtime() + 2500L
                    while (!stopped()) {
                        val event = await(Stage.AUDIO, deadline - SystemClock.elapsedRealtime())
                        if (accept(event)) {
                            deadline = event.at + 1500L
                            if (monitor != null && event.at >= refresh) {
                                refresh = event.at + 2000L
                                runCatching { gatt.readRemoteRssi() }
                            }
                        }
                    }
                } finally {
                    runCatching { gatt.disconnect() }
                    // Drain only the finite snapshot already delivered by Android.
                    try {
                        repeat(queue.size) {
                            val event = queue.poll() ?: return@repeat
                            if (event.type == Stage.AUDIO) accept(event)
                        }
                    } finally {
                        stream.flush(output)
                    }
                }
            } finally {
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
        } catch (_: Cancelled) {
            // Cancel during discovery or while waiting for another notification.
        } catch (_: SecurityException) {
            error("beanPermission")
        }
    }
}

/** Three seconds of authenticated synthetic samples. No Capture, files or model calls. */
internal fun testBean(
    context: Context,
    code: String,
    monitor: BeanMonitor? = null,
    cancel: () -> Boolean,
): String {
    var samples = 0
    var matches = 0
    var first = 0L
    var last = 0L
    var gap = false
    val sine =
        intArrayOf(
            0,
            3135,
            5793,
            7568,
            8192,
            7568,
            5793,
            3135,
            0,
            -3135,
            -5793,
            -7568,
            -8192,
            -7568,
            -5793,
            -3135,
        )
    BeanInput(context) { cancel() || samples >= 48000 }
        .run(code, test = true, monitor = monitor, gap = { gap = true }) { data, at ->
            if (first == 0L) first = at
            last = at
            for (v in data) {
                if (kotlin.math.abs(v.toInt() - sine[samples % 16]) < 1500) matches++
                samples++
            }
        }
    if (cancel()) return ""
    check(samples >= 48000 && matches * 10 > samples * 9) { "beanProtocol" }
    return if (gap || last - first !in 2500L..3600L) "beanWeak" else "beanOk"
}
