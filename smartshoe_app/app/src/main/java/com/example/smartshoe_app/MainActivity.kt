package com.example.smartshoe_app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Bundle
import android.telephony.SmsManager
import android.util.Log
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.io.IOException
import java.io.InputStream
import java.util.*

class MainActivity : AppCompatActivity() {

    private val TAG = "MainActivity"

    private val DEVICE_NAME = "esp_falldetected"
    private var SMS_NUMBER = "+916381800456"

    private val SPP_UUID: UUID =
        UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    @Volatile
    private var isListening = false
    @Volatile
    private var hasSentFallAlert = false  // <-- Added flag here

    private var bluetoothSocket: BluetoothSocket? = null
    private var bluetoothAdapter: BluetoothAdapter? = null

    private val runtimePermissions: Array<String>
        get() {
            val perms = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.SEND_SMS
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
                perms.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            return perms.toTypedArray()
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted = runtimePermissions.all { perm ->
                val r = result[perm]
                r == null || r
            }
            if (granted) {
                safeStartBluetoothConnect()
            } else {
                Toast.makeText(
                    this,
                    "Permissions denied. App cannot proceed.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val bluetoothManager =
            getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter

        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        val btnConnect: Button = findViewById(R.id.btnConnect)
        btnConnect.setOnClickListener {
            checkAndRequestPermissions()
        }
    }

    private fun checkAndRequestPermissions() {
        val missing = runtimePermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            safeStartBluetoothConnect()
        } else {
            permissionLauncher.launch(runtimePermissions)
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeStartBluetoothConnect() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(
                this,
                "BLUETOOTH_CONNECT permission missing.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        Thread {
            connectToPairedDeviceAndListen()
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun createBluetoothSocket(device: BluetoothDevice): BluetoothSocket? {
        return try {
            device.createRfcommSocketToServiceRecord(SPP_UUID)
        } catch (e: IOException) {
            try {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            } catch (e2: Exception) {
                Log.e(TAG, "Could not create fallback socket", e2)
                null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToPairedDeviceAndListen() {
        hasSentFallAlert = false  // <-- Reset flag on new connection

        isListening = false

        if (bluetoothAdapter == null) {
            runOnUiThread {
                Toast.makeText(this, "Bluetooth not supported", Toast.LENGTH_LONG).show()
            }
            return
        }

        if (bluetoothAdapter?.isEnabled != true) {
            runOnUiThread {
                Toast.makeText(this, "Please enable Bluetooth and try again.", Toast.LENGTH_LONG).show()
            }
            return
        }

        val pairedDevices: Set<BluetoothDevice>? = try {
            bluetoothAdapter?.bondedDevices
        } catch (se: SecurityException) {
            Log.e(TAG, "Missing BLUETOOTH_CONNECT when reading bonded devices", se)
            runOnUiThread {
                Toast.makeText(this, "Missing Bluetooth permission", Toast.LENGTH_LONG).show()
            }
            return
        }

        val device = pairedDevices?.firstOrNull { it.name.equals(DEVICE_NAME, ignoreCase = true) }

        if (device == null) {
            runOnUiThread {
                Toast.makeText(
                    this,
                    "Device '$DEVICE_NAME' not paired. Please pair it via system settings.",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        try {
            if (bluetoothAdapter?.isDiscovering == true) bluetoothAdapter?.cancelDiscovery()

            val socket = createBluetoothSocket(device)
            if (socket == null) {
                runOnUiThread {
                    Toast.makeText(this, "Could not create Bluetooth socket", Toast.LENGTH_LONG).show()
                }
                return
            }

            Log.d(TAG, "Attempting to connect to ${device.name} (${device.address})")
            socket.connect()
            bluetoothSocket = socket
            runOnUiThread {
                Toast.makeText(this, "Connected to $DEVICE_NAME", Toast.LENGTH_SHORT).show()
            }
            listenForMessages(socket)
        } catch (io: IOException) {
            Log.e(TAG, "Bluetooth connection failed", io)
            runOnUiThread {
                Toast.makeText(
                    this,
                    "Connection failed: ${io.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun listenForMessages(socket: BluetoothSocket) {
        isListening = true
        var input: InputStream? = null
        try {
            input = socket.inputStream
            val buffer = ByteArray(1024)
            while (isListening) {
                val read = try {
                    input.read(buffer)
                } catch (e: IOException) {
                    Log.e(TAG, "Read error", e)
                    break
                }
                if (read <= 0) continue
                val msg = String(buffer, 0, read).trim()
                Log.d(TAG, "BT received: $msg")
                if (msg.contains("FALL", ignoreCase = true)) {
                    if (!hasSentFallAlert) {  // <-- Check flag
                        hasSentFallAlert = true // Set flag to avoid repeats
                        runOnUiThread {
                            Toast.makeText(this, "Fall message received", Toast.LENGTH_SHORT).show()
                        }
                        requestLocationAndSendSms()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Listening error", e)
        } finally {
            try {
                input?.close()
            } catch (_: Exception) {
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
            bluetoothSocket = null
            isListening = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestLocationAndSendSms() {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            runOnUiThread {
                Toast.makeText(this, "Location permission missing", Toast.LENGTH_LONG).show()
            }
            return
        }

        val cts = CancellationTokenSource()
        fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
            .addOnSuccessListener { location: Location? ->
                if (location != null) {
                    sendSmsWithLocation(location.latitude, location.longitude)
                } else {
                    fusedLocationClient.lastLocation.addOnSuccessListener { last: Location? ->
                        if (last != null) sendSmsWithLocation(last.latitude, last.longitude)
                        else runOnUiThread {
                            Toast.makeText(this, "Unable to obtain location", Toast.LENGTH_LONG)
                                .show()
                        }
                    }
                }
            }
    }

    private fun sendSmsWithLocation(lat: Double, lon: Double) {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.SEND_SMS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            runOnUiThread {
                Toast.makeText(this, "SMS permission missing", Toast.LENGTH_LONG).show()
            }
            return
        }

        val msg = "FALL ALERT! Location: https://maps.google.com/?q=$lat,$lon"
        try {
            val smsManager = getSystemService(SmsManager::class.java)
            smsManager.sendTextMessage(SMS_NUMBER, null, msg, null, null)
            runOnUiThread {
                Toast.makeText(this, "SMS sent to $SMS_NUMBER", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "SMS send failed", e)
            runOnUiThread {
                Toast.makeText(this, "SMS failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroy() {
        isListening = false
        try {
            bluetoothSocket?.close()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
