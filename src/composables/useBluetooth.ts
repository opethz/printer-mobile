import { ref, onMounted, computed } from 'vue'
import { Capacitor } from '@capacitor/core'
import { usePrinterStore } from '@/stores/printer'
import {
  getActiveTransport,
  getBleTransport,
  getClassicTransport,
  getTransport,
  setActiveTransport
} from '@/services/transport'
import { isClassicSupported } from '@/services/native/BluetoothClassicBridge'
import type { PrinterTransport } from '@/services/transport/PrinterTransport'
import type { Printer, TransportDevice, TransportKind } from '@/types/printer'

// Platform detection
const isNative = Capacitor.isNativePlatform()
const isWeb = !isNative

// Web Bluetooth support detection
const hasWebBluetooth = typeof navigator !== 'undefined' && 'bluetooth' in navigator

const AUTO_RECONNECT_TIMEOUT_MS = 5500

// Module-level single-flight state so concurrent callers across views never open duplicate
// BLE or Classic RFCOMM connections. WeakSet avoids retaining cleared job Blobs in memory.
let autoReconnectPromise: Promise<boolean> | null = null
const attemptedAutoReconnectKeys = new WeakSet<object>()
const isAutoReconnecting = ref(false)
const autoReconnectTargetName = ref<string | null>(null)
const autoReconnectError = ref<string | null>(null)

export function useBluetoothService() {
  const printerStore = usePrinterStore()
  const bluetoothService = getBleTransport()
  const initialized = ref(false)
  const platformSupported = ref(isNative || hasWebBluetooth)

  // Platform info for UI
  const platformInfo = computed(() => ({
    isNative,
    isWeb,
    hasWebBluetooth,
    supported: platformSupported.value,
    message: getPlatformMessage()
  }))

  function getPlatformMessage(): string | null {
    if (isNative) return null
    if (!hasWebBluetooth) {
      return 'Bluetooth tidak tersedia di browser ini. Gunakan Chrome/Edge atau install aplikasi Android untuk fitur Bluetooth.'
    }
    return 'Mode Web: Bluetooth terbatas. Install aplikasi Android untuk pengalaman terbaik.'
  }

  async function initialize() {
    if (initialized.value) return

    // Skip initialization if platform doesn't support Bluetooth
    if (!platformSupported.value) {
      printerStore.setError(getPlatformMessage())
      return
    }

    try {
      await bluetoothService.initialize()
      initialized.value = true
    } catch (error) {
      console.error('Failed to initialize Bluetooth:', error)
      printerStore.setError('Failed to initialize Bluetooth')
    }
  }

  async function isAvailable(): Promise<boolean> {
    if (!platformSupported.value) return false
    await initialize()
    return bluetoothService.isAvailable()
  }

  /** Bluetooth Classic is Android-only and independent of the BLE radio state. */
  async function isClassicAvailable(): Promise<boolean> {
    if (!isClassicSupported()) return false
    return getClassicTransport().isAvailable()
  }

  async function startScan() {
    await initialize()
    printerStore.setScanning(true)
    printerStore.clearDiscoveredDevices()
    printerStore.setError(null)

    try {
      await bluetoothService.startScan((device) => {
        printerStore.addDiscoveredDevice({
          deviceId: device.deviceId,
          name: device.name,
          rssi: device.rssi
        })
      })

      // Auto-stop after timeout
      setTimeout(async () => {
        if (printerStore.isScanning) {
          await stopScan()
        }
      }, 10000)
    } catch (error) {
      printerStore.setScanning(false)
      throw error
    }
  }

  async function stopScan() {
    try {
      await bluetoothService.stopScan()
    } finally {
      printerStore.setScanning(false)
    }
  }

  /**
   * Devices already paired in Android's Bluetooth settings.
   *
   * Classic SPP printers cannot be found by a BLE scan, so the user pairs them in the system
   * settings first and we list them from there.
   */
  async function listPairedDevices(): Promise<TransportDevice[]> {
    if (!isClassicSupported()) return []

    try {
      return await getClassicTransport().listBondedDevices()
    } catch (error) {
      console.error('Failed to list paired devices:', error)
      printerStore.setError(error instanceof Error ? error.message : 'Failed to list paired devices')
      return []
    }
  }

  async function connect(deviceId: string, deviceName: string | null) {
    printerStore.setConnectionState('connecting')
    printerStore.setError(null)

    try {
      await bluetoothService.connect(deviceId)

      const printer: Printer = {
        id: deviceId,
        name: deviceName || 'Unknown Printer',
        type: 'bluetooth',
        address: deviceId,
        isConnected: true,
        paperWidth: 58,
        transport: 'ble',
        lastConnected: new Date()
      }

      setActiveTransport(bluetoothService)
      printerStore.setCurrentPrinter(printer)
      printerStore.setConnectionState('connected')
      printerStore.savePrinter(printer)
      printerStore.setLastPrinter(printer)
      autoReconnectError.value = null
      autoReconnectTargetName.value = null

      // Stop scanning if still running
      if (printerStore.isScanning) {
        await stopScan()
      }
    } catch (error) {
      printerStore.setConnectionState('error')
      printerStore.setError(error instanceof Error ? error.message : 'Connection failed')
      throw error
    }
  }

  /**
   * Connect over Bluetooth Classic SPP/RFCOMM.
   *
   * Separate from `connect()` on purpose: it targets a different radio, needs no scan (the
   * device is already paired), and uses a MAC address rather than a BLE device id.
   */
  async function connectClassic(address: string, deviceName: string | null) {
    printerStore.setConnectionState('connecting')
    printerStore.setError(null)

    const transport = getClassicTransport()

    try {
      await transport.connect(address)

      const printer: Printer = {
        id: address,
        name: deviceName || 'Unknown Printer',
        type: 'bluetooth',
        address,
        isConnected: true,
        paperWidth: 58,
        transport: 'classic',
        lastConnected: new Date()
      }

      setActiveTransport(transport)
      printerStore.setCurrentPrinter(printer)
      printerStore.setConnectionState('connected')
      printerStore.savePrinter(printer)
      printerStore.setLastPrinter(printer)
      autoReconnectError.value = null
      autoReconnectTargetName.value = null
    } catch (error) {
      printerStore.setConnectionState('error')
      printerStore.setError(error instanceof Error ? error.message : 'Connection failed')
      throw error
    }
  }

  /** Connect a printer that was restored from storage, using the transport it was saved with. */
  async function connectSaved(printer: Printer) {
    if (printer.transport === 'classic') {
      return connectClassic(printer.address, printer.name)
    }
    return connect(printer.address, printer.name)
  }

  /**
   * Single-flight auto-reconnect to the last successfully connected printer.
   *
   * Bounded by a short timeout so an offline/out-of-range printer degrades gracefully instead
   * of blocking the user from seeing their receipt preview or connecting manually.
   *
   * When `attemptKey` is supplied, the same key will only trigger one automatic attempt even
   * if the first attempt failed quickly before the destination view mounted.
   */
  async function autoReconnectLastPrinter(
    timeoutMs = AUTO_RECONNECT_TIMEOUT_MS,
    attemptKey?: object
  ): Promise<boolean> {
    if (printerStore.isConnected) return true
    if (autoReconnectPromise) return autoReconnectPromise
    if (attemptKey && attemptedAutoReconnectKeys.has(attemptKey)) return false
    if (printerStore.isConnecting) return false

    if (attemptKey) {
      attemptedAutoReconnectKeys.add(attemptKey)
    }

    printerStore.loadSavedPrinters()
    printerStore.loadLastPrinter()

    const target = printerStore.lastPrinter
    if (!target) {
      autoReconnectError.value = null
      autoReconnectTargetName.value = null
      return false
    }

    const kind: TransportKind = target.transport === 'classic' ? 'classic' : 'ble'
    if (kind === 'classic' && !isClassicSupported()) return false
    if (kind === 'ble' && !platformSupported.value) return false

    autoReconnectPromise = (async (): Promise<boolean> => {
      let timeoutId: ReturnType<typeof setTimeout> | null = null
      let timedOut = false
      const transport = kind === 'classic' ? getClassicTransport() : bluetoothService

      isAutoReconnecting.value = true
      autoReconnectTargetName.value = target.name || target.address
      autoReconnectError.value = null
      printerStore.setConnectionState('connecting')
      printerStore.setError(null)

      try {
        const connectTask = (async () => {
          if (kind === 'classic') {
            const enabled = await getClassicTransport().isAvailable()
            if (!enabled) {
              throw new Error('Bluetooth tidak aktif')
            }
            await transport.connect(target.address)
          } else {
            await initialize()
            const enabled = await bluetoothService.isAvailable()
            if (!enabled) {
              throw new Error('Bluetooth tidak aktif')
            }
            await bluetoothService.connect(target.address)
          }
        })()

        // If the underlying connect resolves after timeout fired, close the orphaned socket
        // rather than leaving it connected while the UI reports disconnected.
        connectTask.then(() => {
          if (timedOut) {
            void transport.disconnect().catch(() => {})
          }
        }).catch(() => {})

        const timeoutPromise = new Promise<never>((_, reject) => {
          timeoutId = setTimeout(() => {
            timedOut = true
            reject(new Error(`Timeout setelah ${Math.round(timeoutMs / 1000)} detik`))
          }, timeoutMs)
        })

        await Promise.race([connectTask, timeoutPromise])

        if (timedOut) {
          return false
        }

        const connectedPrinter: Printer = {
          ...target,
          isConnected: true,
          transport: kind,
          lastConnected: new Date()
        }

        setActiveTransport(transport)
        printerStore.setCurrentPrinter(connectedPrinter)
        printerStore.setConnectionState('connected')
        printerStore.savePrinter(connectedPrinter)
        printerStore.setLastPrinter(connectedPrinter)
        autoReconnectError.value = null
        return true
      } catch (error) {
        const message = error instanceof Error ? error.message : 'Gagal menghubungkan ke printer'
        autoReconnectError.value = message
        console.warn('[useBluetooth] Auto-reconnect failed:', message)
        if (!printerStore.isConnected) {
          printerStore.setConnectionState('disconnected')
        }
        return false
      } finally {
        if (timeoutId !== null) {
          clearTimeout(timeoutId)
        }
        isAutoReconnecting.value = false
        autoReconnectPromise = null
      }
    })()

    return autoReconnectPromise
  }

  async function disconnect() {
    const transport = resolveTransport()

    try {
      await transport.disconnect()
    } finally {
      setActiveTransport(null)
      printerStore.setCurrentPrinter(null)
      printerStore.setConnectionState('disconnected')
      autoReconnectError.value = null
    }
  }

  /**
   * The transport in play for the current printer.
   *
   * Falls back to the transport recorded on the saved printer, so printing still works after
   * a reload where no connect() ran in this session.
   */
  function resolveTransport(): PrinterTransport {
    const active = getActiveTransport()
    if (active) return active

    const kind: TransportKind = printerStore.currentPrinter?.transport ?? 'ble'
    return getTransport(kind)
  }

  async function write(data: Uint8Array) {
    const transport = resolveTransport()

    if (!transport.isConnected()) {
      throw new Error('No printer connected')
    }
    await transport.write(data)
  }

  // Initialize on mount
  onMounted(() => {
    initialize()
  })

  return {
    initialize,
    isAvailable,
    isClassicAvailable,
    startScan,
    stopScan,
    listPairedDevices,
    connect,
    connectClassic,
    connectSaved,
    autoReconnectLastPrinter,
    isAutoReconnecting,
    autoReconnectTargetName,
    autoReconnectError,
    disconnect,
    write,
    platformInfo
  }
}
