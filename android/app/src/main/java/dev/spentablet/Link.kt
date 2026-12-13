package dev.spentablet

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.os.Process
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

object Proto {
    /** Must match Program.ServiceUuid on the laptop. */
    val SERVICE_UUID: UUID = UUID.fromString("5e0b7a1c-3f2d-4c8e-9a61-7d2b4f0e8c15")
    const val PORT = 7979
    const val SIZE = 12
    const val PEN: Byte = 1
    const val HELLO: Byte = 2
    const val PING: Byte = 4

    const val IN_RANGE = 1
    const val CONTACT = 2
    const val BARREL = 4
    const val ERASER = 8

    fun putPen(b: ByteBuffer, flags: Int, nx: Float, ny: Float, pressure: Float, tiltX: Int, tiltY: Int) {
        b.put(PEN)
        b.put(flags.toByte())
        b.putShort(u16(nx))
        b.putShort(u16(ny))
        b.putShort(u16(pressure))
        b.put(tiltX.coerceIn(-90, 90).toByte())
        b.put(tiltY.coerceIn(-90, 90).toByte())
        b.putShort(0.toShort())
    }

    private fun u16(v: Float): Short = (v.coerceIn(0f, 1f) * 65535f + 0.5f).toInt().toShort()

    fun buffer(packets: Int): ByteBuffer =
        ByteBuffer.allocate(SIZE * packets).order(ByteOrder.LITTLE_ENDIAN)
}

/**
 * One connection to the laptop. Sending never blocks the UI thread: packets go to a
 * queue that a high-priority writer thread drains, merging whatever has piled up
 * into a single write.
 */
class Link private constructor(
    private val input: InputStream,
    private val output: OutputStream,
    private val closer: Closeable,
    val name: String,
) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile var rttMs: Double = -1.0; private set
    @Volatile var alive = true; private set
    var onClosed: (() -> Unit)? = null

    fun start(screenW: Int, screenH: Int) {
        val hello = Proto.buffer(1).put(Proto.HELLO).put(0.toByte())
            .putShort(screenW.toShort()).putShort(screenH.toShort())
        send(hello.array())

        thread("writer") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val batch = ArrayList<ByteArray>()
            while (alive) {
                batch.add(queue.take())
                queue.drainTo(batch)
                if (!alive) break
                val out = if (batch.size == 1) batch[0] else {
                    val all = ByteArray(batch.sumOf { it.size })
                    var o = 0
                    for (a in batch) { a.copyInto(all, o); o += a.size }
                    all
                }
                batch.clear()
                output.write(out)
                output.flush()
            }
        }
        thread("reader") {
            val buf = ByteArray(Proto.SIZE)
            while (alive) {
                var got = 0
                while (got < Proto.SIZE) {
                    val n = input.read(buf, got, Proto.SIZE - got)
                    if (n < 0) throw java.io.EOFException()
                    got += n
                }
                if (buf[0] == Proto.PING) {
                    val sent = ByteBuffer.wrap(buf, 4, 8).order(ByteOrder.LITTLE_ENDIAN).long
                    rttMs = (System.nanoTime() - sent) / 1e6
                }
            }
        }
        thread("pinger") {
            while (alive) {
                val b = Proto.buffer(1).put(Proto.PING).put(0.toByte()).putShort(0.toShort()).putLong(System.nanoTime())
                send(b.array())
                Thread.sleep(1000)
            }
        }
    }

    fun send(bytes: ByteArray) { if (alive) queue.offer(bytes) }

    fun close() {
        if (!alive) return
        alive = false
        queue.offer(ByteArray(0)) // wake the writer
        runCatching { closer.close() }
        onClosed?.invoke()
    }

    private fun thread(n: String, body: () -> Unit) = Thread({
        try { body() } catch (_: Throwable) { } finally { close() }
    }, n).apply { isDaemon = true; start() }

    companion object {
        @SuppressLint("MissingPermission")
        fun bluetooth(device: BluetoothDevice): Link {
            BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
            val s = device.createRfcommSocketToServiceRecord(Proto.SERVICE_UUID)
            s.connect()
            return Link(s.inputStream, s.outputStream, s, "Bluetooth · ${device.name}")
        }

        fun tcp(host: String, label: String): Link {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, Proto.PORT), 3000)
            return Link(s.getInputStream(), s.getOutputStream(), s, label)
        }
    }
}
