package dev.spentablet

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Pick how to reach the laptop, then open the full-screen pad. */
class MainActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        setContentView(ScrollView(this).apply { addView(list) })
        build()
    }

    override fun onResume() { super.onResume(); build() }

    private fun build() {
        list.removeAllViews()
        heading("SPen Tablet")
        note("Version " + packageManager.getPackageInfo(packageName, 0).versionName)
        note("Start SPenTabletServer.exe on the laptop, then choose a connection.")

        heading("Bluetooth")
        val btPerms = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        if (Build.VERSION.SDK_INT >= 31 &&
            btPerms.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            note("Allow \"Nearby devices\" so the app can connect over Bluetooth.")
            button("Allow Bluetooth access") { requestPermissions(btPerms, 1) }
        } else {
            pairedDevices()
        }

        heading("USB cable (lowest latency)")
        note("On the laptop run:  adb reverse tcp:${Proto.PORT} tcp:${Proto.PORT}")
        button("Connect over USB") { open(PadActivity.MODE_USB, "") }

        heading("Wi-Fi")
        val prefs = getPreferences(Context.MODE_PRIVATE)
        val ip = EditText(this).apply {
            hint = "Laptop IP, e.g. 192.168.1.20"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(prefs.getString("ip", ""))
        }
        list.addView(ip)
        button("Connect over Wi-Fi") {
            val v = ip.text.toString().trim()
            if (v.isNotEmpty()) { prefs.edit().putString("ip", v).apply(); open(PadActivity.MODE_WIFI, v) }
        }
        note("\nTip: press Back (swipe from the edge twice) to leave the pad.")
    }

    @SuppressLint("MissingPermission")
    private fun pairedDevices() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) { note("This phone has no Bluetooth."); return }
        if (!adapter.isEnabled) { note("Turn Bluetooth on, then come back."); return }
        val devices = adapter.bondedDevices.sortedBy { it.name ?: "" }
        if (devices.isEmpty()) note("No paired devices. Pair the laptop in Android Bluetooth settings first.")
        else note("Tap your laptop:")
        for (d in devices) button(d.name ?: d.address) { open(PadActivity.MODE_BT, d.address) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        build()
    }

    private fun open(mode: String, address: String) {
        startActivity(Intent(this, PadActivity::class.java)
            .putExtra(PadActivity.EXTRA_MODE, mode)
            .putExtra(PadActivity.EXTRA_ADDRESS, address))
    }

    private fun heading(s: String) = list.addView(TextView(this).apply {
        text = s; textSize = 20f; setPadding(0, 32, 0, 8)
    })

    private fun note(s: String) = list.addView(TextView(this).apply { text = s; textSize = 14f })

    private fun button(s: String, onClick: (View) -> Unit) = list.addView(Button(this).apply {
        text = s; gravity = Gravity.CENTER; isAllCaps = false; setOnClickListener(onClick)
    })
}
