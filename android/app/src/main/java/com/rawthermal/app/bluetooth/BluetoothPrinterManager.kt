package com.rawthermal.app.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * Manages Bluetooth connection to thermal printers using Classic Bluetooth (RFCOMM)
 * This is used by both BluetoothClassicPlugin (UI) and ThermalPrintService (background).
 *
 * The socket, output stream, and mutex are shared process-wide so both paths coordinate
 * safely instead of opening competing RFCOMM sockets to the same printer MAC address.
 */
class BluetoothPrinterManager(private val context: Context) {
    private var bluetoothAdapter: BluetoothAdapter? = null

    companion object {
        private const val TAG = "BluetoothPrinterManager"

        // Standard Serial Port Profile UUID for Bluetooth printers
        private val SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        // Chunk size for writing data (bytes)
        // Larger chunks = faster printing, most BT SPP can handle 8-16KB
        private const val CHUNK_SIZE = 1024

        // Delay between chunks (ms) - minimal delay, printer buffer handles flow control
        private const val CHUNK_DELAY_MS = 20L

        // Shared in-process RFCOMM state to prevent dual-socket collisions between UI & PrintService
        private val ioMutex = Mutex()
        @Volatile private var sharedSocket: BluetoothSocket? = null
        @Volatile private var sharedOutputStream: OutputStream? = null
        @Volatile private var sharedAddress: String? = null
        @Volatile private var connectedByUi: Boolean = false
    }

    init {
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = bluetoothManager?.adapter
    }

    /**
     * Check if Bluetooth is available and enabled
     */
    fun isBluetoothEnabled(): Boolean {
        return bluetoothAdapter?.isEnabled == true
    }

    /**
     * Connect to a Bluetooth device by its address (coordinated via shared mutex).
     */
    @SuppressLint("MissingPermission")
    suspend fun connect(deviceAddress: String): Result<Unit> = connect(deviceAddress, fromUi = false)

    /**
     * Connect from the UI plugin, marking the shared socket as UI-owned so background
     * print jobs reuse it and do not tear it down when finished.
     */
    suspend fun connectFromUi(deviceAddress: String): Result<Unit> = connect(deviceAddress, fromUi = true)

    @SuppressLint("MissingPermission")
    private suspend fun connect(deviceAddress: String, fromUi: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val result = connectLocked(deviceAddress)
            if (result.isSuccess && fromUi) {
                connectedByUi = true
            } else if (result.isFailure && fromUi) {
                connectedByUi = false
            }
            result
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectLocked(deviceAddress: String): Result<Unit> {
        return try {
            // Disconnect any existing connection first
            disconnectLocked()

            val adapter = bluetoothAdapter
                ?: return Result.failure(Exception("Bluetooth not available"))

            if (!adapter.isEnabled) {
                return Result.failure(Exception("Bluetooth is disabled"))
            }

            val device: BluetoothDevice = try {
                adapter.getRemoteDevice(deviceAddress)
            } catch (e: IllegalArgumentException) {
                return Result.failure(Exception("Invalid Bluetooth address: $deviceAddress"))
            }

            Log.d(TAG, "Connecting to device: ${device.name} ($deviceAddress)")

            // Cancel discovery to speed up connection
            adapter.cancelDiscovery()

            // Create RFCOMM socket and connect
            val newSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            newSocket.connect()
            sharedSocket = newSocket
            sharedOutputStream = newSocket.outputStream
            sharedAddress = deviceAddress

            Log.d(TAG, "Connected successfully to ${device.name}")
            Result.success(Unit)
        } catch (e: IOException) {
            Log.e(TAG, "Connection failed: ${e.message}")
            disconnectLocked()
            Result.failure(Exception("Failed to connect: ${e.message}"))
        } catch (e: SecurityException) {
            Log.e(TAG, "Bluetooth permission denied: ${e.message}")
            Result.failure(Exception("Bluetooth permission denied"))
        }
    }

    /**
     * Write data to the connected printer
     * Data is sent in chunks to prevent buffer overflow
     */
    suspend fun write(data: ByteArray): Result<Unit> = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            writeLocked(data)
        }
    }

    private suspend fun writeLocked(data: ByteArray): Result<Unit> {
        return try {
            val output = sharedOutputStream
                ?: return Result.failure(Exception("Not connected to printer"))

            Log.d(TAG, "Writing ${data.size} bytes to printer")

            // Write in chunks to prevent buffer overflow on printer
            var offset = 0
            while (offset < data.size) {
                val chunkSize = minOf(CHUNK_SIZE, data.size - offset)
                output.write(data, offset, chunkSize)
                output.flush()
                offset += chunkSize

                // Add delay between chunks (except after last chunk)
                if (offset < data.size) {
                    delay(CHUNK_DELAY_MS)
                }
            }

            Log.d(TAG, "Write completed successfully")
            Result.success(Unit)
        } catch (e: IOException) {
            Log.e(TAG, "Write failed: ${e.message}")
            Result.failure(Exception("Write failed: ${e.message}"))
        }
    }

    /**
     * Execute a background print job safely against the shared RFCOMM socket:
     * - If the UI plugin is already connected to [deviceAddress], reuse that socket and leave it open.
     * - If connected to a different address, temporarily disconnect it, print, then restore it.
     * - If disconnected, connect temporarily, print, then close the socket in finally.
     *
     * The mutex is held across the entire job so UI writes and PrintService writes cannot interleave.
     */
    suspend fun withPrintConnection(
        deviceAddress: String,
        block: suspend (writer: suspend (ByteArray) -> Result<Unit>) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val alreadyConnectedToTarget = isConnectedToLocked(deviceAddress)
            val previousUiAddress = if (connectedByUi && !alreadyConnectedToTarget) sharedAddress else null
            var restoredFromStale = false

            if (!alreadyConnectedToTarget) {
                Log.d(TAG, "Opening coordinated RFCOMM connection to $deviceAddress" +
                    if (previousUiAddress != null) " (pausing UI connection $previousUiAddress)" else "")
                val connectResult = connectLocked(deviceAddress)
                if (connectResult.isFailure) {
                    if (previousUiAddress != null) {
                        restoreUiConnectionLocked(previousUiAddress)
                    }
                    return@withLock connectResult
                }
            } else {
                Log.d(TAG, "Reusing active shared RFCOMM socket for $deviceAddress")
            }

            try {
                var wroteAnyBytes = false
                block { bytes ->
                    val firstResult = writeLocked(bytes)
                    if (firstResult.isSuccess) {
                        wroteAnyBytes = true
                        firstResult
                    } else if (alreadyConnectedToTarget && !wroteAnyBytes && !restoredFromStale) {
                        // The existing UI socket may have gone stale (e.g., printer power-cycled).
                        // Reconnect once before any bytes landed so we never duplicate receipt output.
                        Log.w(TAG, "Reused socket failed before writing; reconnecting to $deviceAddress")
                        val reconnect = connectLocked(deviceAddress)
                        if (reconnect.isSuccess) {
                            restoredFromStale = true
                            connectedByUi = true
                            val retryResult = writeLocked(bytes)
                            if (retryResult.isSuccess) {
                                wroteAnyBytes = true
                            }
                            retryResult
                        } else {
                            connectedByUi = false
                            firstResult
                        }
                    } else {
                        firstResult
                    }
                }
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                if (!alreadyConnectedToTarget) {
                    disconnectLocked()
                    if (previousUiAddress != null) {
                        restoreUiConnectionLocked(previousUiAddress)
                    }
                }
            }
        }
    }

    private fun restoreUiConnectionLocked(address: String) {
        Log.d(TAG, "Restoring UI RFCOMM connection to $address")
        val result = connectLocked(address)
        connectedByUi = result.isSuccess
        if (result.isFailure) {
            Log.w(TAG, "Failed to restore UI connection to $address: ${result.exceptionOrNull()?.message}")
        }
    }

    /**
     * Disconnect from the printer (called from UI plugin)
     */
    suspend fun disconnectFromUi() = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            connectedByUi = false
            disconnectLocked()
        }
    }

    /**
     * Disconnect from the printer (legacy synchronous helper).
     * Does not close a socket owned by the UI plugin when invoked from background service teardown.
     */
    fun disconnect() {
        if (connectedByUi) {
            Log.d(TAG, "Skipping disconnect: shared socket is owned by UI plugin")
            return
        }
        disconnectLocked()
    }

    private fun disconnectLocked() {
        try {
            sharedOutputStream?.close()
        } catch (e: IOException) {
            Log.w(TAG, "Error closing output stream: ${e.message}")
        }

        try {
            sharedSocket?.close()
        } catch (e: IOException) {
            Log.w(TAG, "Error closing socket: ${e.message}")
        }

        sharedOutputStream = null
        sharedSocket = null
        sharedAddress = null
        Log.d(TAG, "Disconnected")
    }

    /**
     * Check if currently connected
     */
    fun isConnected(): Boolean {
        return sharedSocket?.isConnected == true
    }

    private fun isConnectedToLocked(address: String): Boolean {
        return sharedSocket?.isConnected == true &&
            sharedOutputStream != null &&
            sharedAddress.equals(address, ignoreCase = true)
    }

    /**
     * Get bonded (paired) Bluetooth devices
     */
    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDevice> {
        return try {
            bluetoothAdapter?.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            Log.e(TAG, "Permission denied for bonded devices: ${e.message}")
            emptyList()
        }
    }
}
