import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import type { Printer, BluetoothDevice, ConnectionState, PrintJob } from '@/types/printer'
import { syncPrinterConfigToNative } from '@/services/native/PrinterConfigBridge'
import { useSettingsStore } from './settings'

const LAST_PRINTER_STORAGE_KEY = 'lastConnectedPrinter'

function normalizeStoredPrinter(raw: unknown): Printer | null {
  if (!raw || typeof raw !== 'object') return null
  const candidate = raw as Partial<Printer>
  const address = typeof candidate.address === 'string' && candidate.address.length > 0
    ? candidate.address
    : typeof candidate.id === 'string' && candidate.id.length > 0
      ? candidate.id
      : null
  if (!address) return null

  return {
    id: typeof candidate.id === 'string' && candidate.id.length > 0 ? candidate.id : address,
    name: typeof candidate.name === 'string' && candidate.name.length > 0 ? candidate.name : 'Unknown Printer',
    type: candidate.type === 'wifi' || candidate.type === 'usb' ? candidate.type : 'bluetooth',
    address,
    isConnected: false,
    paperWidth: candidate.paperWidth === 80 ? 80 : 58,
    transport: candidate.transport === 'classic' ? 'classic' : 'ble',
    lastConnected: candidate.lastConnected ? new Date(candidate.lastConnected) : undefined
  }
}

export const usePrinterStore = defineStore('printer', () => {
  // State
  const discoveredDevices = ref<BluetoothDevice[]>([])
  const savedPrinters = ref<Printer[]>([])
  const currentPrinter = ref<Printer | null>(null)
  const lastPrinter = ref<Printer | null>(null)
  const connectionState = ref<ConnectionState>('disconnected')
  const isScanning = ref(false)
  const printQueue = ref<PrintJob[]>([])
  const error = ref<string | null>(null)

  // Getters
  const isConnected = computed(() => connectionState.value === 'connected')
  const isConnecting = computed(() => connectionState.value === 'connecting')
  const hasPendingJobs = computed(() => printQueue.value.some(job => job.status === 'pending'))

  // Actions
  function setDiscoveredDevices(devices: BluetoothDevice[]) {
    discoveredDevices.value = devices
  }

  function addDiscoveredDevice(device: BluetoothDevice) {
    const index = discoveredDevices.value.findIndex(d => d.deviceId === device.deviceId)
    if (index === -1) {
      discoveredDevices.value.push(device)
    } else {
      discoveredDevices.value[index] = device
    }
  }

  function clearDiscoveredDevices() {
    discoveredDevices.value = []
  }

  function setCurrentPrinter(printer: Printer | null) {
    currentPrinter.value = printer
    // Sync full printer metadata (id, name, address, paperWidth, transport) to native configManager
    syncToNative(printer?.id ?? null)
  }

  function setConnectionState(state: ConnectionState) {
    connectionState.value = state
  }

  function setScanning(scanning: boolean) {
    isScanning.value = scanning
  }

  function setError(err: string | null) {
    error.value = err
  }

  function addPrintJob(job: PrintJob) {
    printQueue.value.push(job)
  }

  function updatePrintJob(jobId: string, updates: Partial<PrintJob>) {
    const index = printQueue.value.findIndex(job => job.id === jobId)
    if (index !== -1) {
      const current = printQueue.value[index]!
      printQueue.value[index] = {
        id: updates.id ?? current.id,
        data: updates.data ?? current.data,
        status: updates.status ?? current.status,
        createdAt: updates.createdAt ?? current.createdAt,
        completedAt: updates.completedAt ?? current.completedAt,
        error: updates.error ?? current.error
      }
    }
  }

  function removePrintJob(jobId: string) {
    printQueue.value = printQueue.value.filter(job => job.id !== jobId)
  }

  function savePrinter(printer: Printer) {
    const index = savedPrinters.value.findIndex(p => p.id === printer.id)
    if (index === -1) {
      savedPrinters.value.push(printer)
    } else {
      savedPrinters.value[index] = printer
    }
    // Persist to localStorage
    localStorage.setItem('savedPrinters', JSON.stringify(savedPrinters.value))
    // Sync to native for Print Service
    syncToNative()
  }

  function syncToNative(overrideCurrentPrinterId?: string | null) {
    const settingsStore = useSettingsStore()
    const printersToSync: Printer[] = savedPrinters.value
      .map(p => normalizeStoredPrinter(p))
      .filter((p): p is Printer => p !== null)

    const ensurePresent = (candidate: Printer | null) => {
      if (!candidate) return
      const normalized = normalizeStoredPrinter(candidate)
      if (!normalized) return
      const idx = printersToSync.findIndex(p => p.id === normalized.id)
      if (idx === -1) {
        printersToSync.push(normalized)
      } else {
        printersToSync[idx] = { ...normalized, isConnected: candidate.isConnected }
      }
    }

    ensurePresent(lastPrinter.value)
    ensurePresent(currentPrinter.value)

    const targetCurrentId = overrideCurrentPrinterId !== undefined
      ? overrideCurrentPrinterId
      : (currentPrinter.value?.id ?? lastPrinter.value?.id ?? null)

    syncPrinterConfigToNative(
      printersToSync,
      targetCurrentId,
      settingsStore.settings as unknown as Record<string, unknown>
    )
  }

  function setLastPrinter(printer: Printer | null) {
    const normalized = printer ? normalizeStoredPrinter({
      ...printer,
      lastConnected: printer.lastConnected ?? new Date()
    }) : null
    lastPrinter.value = normalized
    if (typeof localStorage === 'undefined') return
    if (normalized) {
      localStorage.setItem(LAST_PRINTER_STORAGE_KEY, JSON.stringify({
        ...normalized,
        lastConnected: normalized.lastConnected?.toISOString() ?? new Date().toISOString()
      }))
    } else {
      localStorage.removeItem(LAST_PRINTER_STORAGE_KEY)
    }
    syncToNative(currentPrinter.value?.id ?? normalized?.id ?? null)
  }

  function loadLastPrinter() {
    if (typeof localStorage === 'undefined') return
    try {
      const stored = localStorage.getItem(LAST_PRINTER_STORAGE_KEY)
      if (stored) {
        const parsed = normalizeStoredPrinter(JSON.parse(stored))
        if (parsed) {
          lastPrinter.value = parsed
          return
        }
      }
    } catch {
      // Fall back to savedPrinters below if stored JSON is corrupted.
    }

    // Backwards compatibility for installs that saved printers before lastConnectedPrinter existed.
    if (savedPrinters.value.length > 0) {
      const withTimestamp = savedPrinters.value
        .map(p => normalizeStoredPrinter(p))
        .filter((p): p is Printer => p !== null)
      if (withTimestamp.length > 0) {
        withTimestamp.sort((a, b) => (b.lastConnected?.getTime() ?? 0) - (a.lastConnected?.getTime() ?? 0))
        lastPrinter.value = withTimestamp[0] ?? null
        return
      }
    }

    lastPrinter.value = null
  }

  function loadSavedPrinters() {
    if (typeof localStorage === 'undefined') return
    const saved = localStorage.getItem('savedPrinters')
    if (saved) {
      try {
        const parsed = JSON.parse(saved)
        if (Array.isArray(parsed)) {
          savedPrinters.value = parsed
        }
      } catch {
        savedPrinters.value = []
      }
    }
    if (!lastPrinter.value) {
      loadLastPrinter()
    }
  }

  function removeSavedPrinter(printerId: string) {
    savedPrinters.value = savedPrinters.value.filter(p => p.id !== printerId)
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem('savedPrinters', JSON.stringify(savedPrinters.value))
    }
    if (lastPrinter.value?.id === printerId) {
      setLastPrinter(null)
    }
    // Sync to native for Print Service
    syncToNative()
  }

  // Hydrate persisted printers immediately so cold-start share auto-reconnect has metadata ready,
  // and push the hydrated printer metadata to native SharedPreferences so PrintService sees it.
  loadSavedPrinters()
  loadLastPrinter()
  if (savedPrinters.value.length > 0 || lastPrinter.value) {
    syncToNative(currentPrinter.value?.id ?? lastPrinter.value?.id ?? null)
  }

  return {
    // State
    discoveredDevices,
    savedPrinters,
    currentPrinter,
    lastPrinter,
    connectionState,
    isScanning,
    printQueue,
    error,

    // Getters
    isConnected,
    isConnecting,
    hasPendingJobs,

    // Actions
    setDiscoveredDevices,
    addDiscoveredDevice,
    clearDiscoveredDevices,
    setCurrentPrinter,
    setLastPrinter,
    setConnectionState,
    setScanning,
    setError,
    addPrintJob,
    updatePrintJob,
    removePrintJob,
    savePrinter,
    syncToNative,
    loadSavedPrinters,
    loadLastPrinter,
    removeSavedPrinter
  }
})
