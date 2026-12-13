package dev.spentablet

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** The whole phone screen becomes the tablet surface, mapped to the whole laptop screen. */
class PadActivity : Activity() {
    private lateinit var pad: PadView
    @Volatile private var link: Link? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        pad = PadView(this)
        setContentView(pad)
        connect()
    }

    @SuppressLint("MissingPermission")
    private fun connect() {
        val mode = intent.getStringExtra(EXTRA_MODE)
        val address = intent.getStringExtra(EXTRA_ADDRESS) ?: ""
        pad.status = "Connecting…"
        Thread {
            try {
                val l = when (mode) {
                    MODE_BT -> {
                        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                        Link.bluetooth(bm.adapter.getRemoteDevice(address))
                    }
                    MODE_USB -> Link.tcp("127.0.0.1", "USB")
                    else -> Link.tcp(address, "Wi-Fi · $address")
                }
                l.onClosed = { main.post { pad.status = "Disconnected — press Back"; pad.invalidate() } }
                main.post {
                    link = l
                    l.start(pad.width, pad.height)
                    pad.status = l.name
                    pad.invalidate()
                }
            } catch (e: Exception) {
                main.post { pad.status = "Could not connect: ${e.message}\nPress Back"; pad.invalidate() }
            }
        }.start()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    override fun onDestroy() {
        link?.close()
        super.onDestroy()
    }

    inner class PadView(ctx: Context) : View(ctx) {
        var status = ""
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(110, 110, 110); textSize = 34f
        }
        private val border = Paint().apply {
            color = Color.rgb(40, 40, 40); style = Paint.Style.STROKE; strokeWidth = 3f
        }
        private var contact = false
        private val pendingLeave = Runnable { sendLeave() }

        init {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            // Refresh the latency read-out a few times a second.
            val tick = object : Runnable {
                override fun run() { invalidate(); postDelayed(this, 500) }
            }
            post(tick)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            // Deliver pen events the instant they arrive instead of once per frame.
            if (Build.VERSION.SDK_INT >= 30) requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            // Stop edge swipes with the pen from turning into the system Back gesture.
            if (Build.VERSION.SDK_INT >= 29) {
                val w = r - l; val h = b - t; val edge = (48 * resources.displayMetrics.density).toInt()
                systemGestureExclusionRects = listOf(Rect(0, 0, edge, h), Rect(w - edge, 0, w, h))
            }
        }

        override fun onDraw(c: Canvas) {
            c.drawRect(1.5f, 1.5f, width - 1.5f, height - 1.5f, border)
            val l = link
            val rtt = l?.rttMs ?: -1.0
            var y = 60f
            for (line in status.split('\n')) { c.drawText(line, 40f, y, text); y += 44f }
            if (l != null && l.alive && rtt >= 0)
                c.drawText("round trip %.1f ms (one-way ≈ %.1f ms)".format(rtt, rtt / 2), 40f, y, text)
        }

        private fun stylusIndex(e: MotionEvent): Int {
            for (i in 0 until e.pointerCount) {
                val t = e.getToolType(i)
                if (t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER) return i
            }
            return -1
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(e)
            val i = stylusIndex(e)
            if (i < 0) return true // fingers and palm are ignored (palm rejection)
            removeCallbacks(pendingLeave)

            val ending = when (e.actionMasked) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                MotionEvent.ACTION_POINTER_UP -> e.actionIndex == i
                else -> false
            }
            sendSamples(e, i, contactNow = !ending)
            contact = !ending
            // If no hover events follow the lift, take the pen out of range on the laptop.
            if (ending) postDelayed(pendingLeave, 300)
            return true
        }

        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            val i = stylusIndex(e)
            if (i < 0) return super.onGenericMotionEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    removeCallbacks(pendingLeave)
                    sendSamples(e, i, contactNow = false)
                }
                // Samsung sends HOVER_EXIT right before the pen touches down; wait a moment
                // so a tap doesn't make the cursor leave and re-enter on the laptop.
                MotionEvent.ACTION_HOVER_EXIT -> postDelayed(pendingLeave, 60)
            }
            return true
        }

        private fun sendLeave() {
            val b = Proto.buffer(1)
            Proto.putPen(b, 0, 0f, 0f, 0f, 0, 0)
            link?.send(b.array())
        }

        /** Sends every sample in the event, including the ones batched between frames. */
        private fun sendSamples(e: MotionEvent, i: Int, contactNow: Boolean) {
            val l = link ?: return
            val n = e.historySize
            val b = Proto.buffer(n + 1)
            val w = (width - 1).coerceAtLeast(1).toFloat()
            val h = (height - 1).coerceAtLeast(1).toFloat()
            var flags = Proto.IN_RANGE
            val bs = e.buttonState
            if (bs and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY) != 0) flags = flags or Proto.BARREL
            if (e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER) flags = flags or Proto.ERASER
            val inContact = contactNow && e.actionMasked != MotionEvent.ACTION_HOVER_MOVE

            for (k in 0 until n) {
                val f = if (inContact) flags or Proto.CONTACT else flags
                put(b, f, e.getHistoricalX(i, k) / w, e.getHistoricalY(i, k) / h,
                    e.getHistoricalPressure(i, k),
                    e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, i, k),
                    e.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, i, k))
            }
            val f = if (inContact) flags or Proto.CONTACT else flags
            put(b, f, e.getX(i) / w, e.getY(i) / h, e.getPressure(i),
                e.getAxisValue(MotionEvent.AXIS_TILT, i), e.getAxisValue(MotionEvent.AXIS_ORIENTATION, i))
            l.send(b.array())
        }

        private fun put(b: java.nio.ByteBuffer, flags: Int, nx: Float, ny: Float, p: Float, tilt: Float, orient: Float) {
            // Android: tilt = angle from vertical, orientation = direction the pen points.
            // Windows: tiltX positive = leaning right, tiltY positive = leaning toward the user.
            val t = tan(tilt.toDouble())
            val tx = Math.toDegrees(atan(t * sin(orient.toDouble()))).toInt()
            val ty = Math.toDegrees(-atan(t * cos(orient.toDouble()))).toInt()
            val pressure = if (flags and Proto.CONTACT != 0) p else 0f
            Proto.putPen(b, flags, nx, ny, pressure, tx, ty)
        }
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_ADDRESS = "address"
        const val MODE_BT = "bt"
        const val MODE_USB = "usb"
        const val MODE_WIFI = "wifi"
    }
}
