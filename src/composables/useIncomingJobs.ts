import { onMounted, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import { Capacitor, type PluginListenerHandle } from '@capacitor/core'
import { App } from '@capacitor/app'
import { useIncomingStore } from '@/stores/incoming'
import { usePrinterStore } from '@/stores/printer'
import { useBluetoothService } from '@/composables/useBluetooth'
import { buildIncomingJob, type IncomingJobRequest } from '@/services/share/incoming'
import {
  SHARED_INTENT_EVENT,
  getSharedPayloadNative,
  isShareIntentSupported
} from '@/services/native/ShareIntentBridge'
import {
  hasPendingPrintJobsNative,
  getPendingJobDataNative,
  removePendingPrintJobNative
} from '@/services/native/PrinterConfigBridge'

/** The route that knows how to preview and print a document. */
const PRINT_ROUTE = '/file-print'
const PENDING_PRINT_JOB_EVENT = 'pendingPrintJob'

// Module-level concurrency guard so cold start, appStateChange, and native window events
// never read or dispatch the same queued PrintService job twice.
let collectingPendingJob = false

/**
 * Routes documents that arrive from outside the app to the print screen.
 *
 * Mounted once, from App.vue, so a share or Android PrintService pending job is picked up
 * no matter which screen the user is on.
 */
export function useIncomingJobs() {
  const router = useRouter()
  const incoming = useIncomingStore()
  const printerStore = usePrinterStore()
  const { autoReconnectLastPrinter } = useBluetoothService()

  /**
   * Validate, store, and navigate. Returns false when the document cannot be printed, in which
   * case the reason is left in the store for the print screen to show.
   */
  async function accept(request: IncomingJobRequest): Promise<boolean> {
    const result = buildIncomingJob(request)

    if (!result.ok) {
      incoming.setProblem(result.reason)
      return false
    }

    incoming.set(result.job)

    // Kick off the single-flight auto-reconnect immediately so it overlaps with route
    // navigation and PDF thumbnail rendering. FilePrintView shares the same job key so it
    // awaits the in-flight attempt instead of retrying a fast failure on mount.
    if (!printerStore.isConnected) {
      void autoReconnectLastPrinter(undefined, result.job)
    }

    // Already on the print screen: the store change is enough, and pushing the current route
    // again would be a redundant navigation.
    if (router.currentRoute.value.path !== PRINT_ROUTE) {
      await router.push(PRINT_ROUTE)
    }

    return true
  }

  /**
   * Pull anything the native side is holding.
   *
   * This is the reliable half of the mechanism: on a cold start the intent is handled before
   * the page exists, so the pushed event is lost, but the payload is still waiting to be
   * collected. Returns false when there was nothing to collect.
   */
  async function collectSharedIntent(): Promise<boolean> {
    const payload = await getSharedPayloadNative()
    if (!payload) return false

    return accept({ ...payload, source: 'share' })
  }

  /**
   * Check for PrintService pending jobs queued while no printer was active or when the active
   * printer uses BLE. Routes to FilePrintView with autoPrint enabled; FilePrintView deletes
   * the native pending job entry only after printing succeeds.
   */
  async function collectPendingPrintJob(): Promise<boolean> {
    if (!Capacitor.isNativePlatform()) return false
    if (collectingPendingJob) return false

    collectingPendingJob = true
    try {
      const { jobs } = await hasPendingPrintJobsNative()
      const next = jobs[0]
      if (!next) return false

      // Already loaded in the incoming store — avoid disrupting preview or active print.
      if (incoming.job?.jobId === next.id) return false

      const data = await getPendingJobDataNative(next.id)
      if (!data) {
        // Cached PDF is gone (cache cleared, etc.). Remove the stale entry so the queue moves on.
        await removePendingPrintJobNative(next.id)
        return false
      }

      const result = buildIncomingJob({
        source: 'pending-job',
        jobId: next.id,
        name: data.title,
        mimeType: data.mimeType,
        base64: data.base64,
        autoPrint: true
      })

      if (!result.ok) {
        await removePendingPrintJobNative(next.id)
        incoming.setProblem(result.reason)
        return false
      }

      incoming.set(result.job)

      if (!printerStore.isConnected) {
        void autoReconnectLastPrinter(undefined, result.job)
      }

      if (router.currentRoute.value.path !== PRINT_ROUTE) {
        await router.push(PRINT_ROUTE)
      }

      return true
    } catch (error) {
      console.error('[useIncomingJobs] Failed to collect pending print job:', error)
      return false
    } finally {
      collectingPendingJob = false
    }
  }

  function handleSharedIntentEvent() {
    void collectSharedIntent()
  }

  function handlePendingPrintJobEvent() {
    void collectPendingPrintJob()
  }

  let appStateListener: PluginListenerHandle | null = null
  let unmounted = false

  onMounted(async () => {
    window.addEventListener(SHARED_INTENT_EVENT, handleSharedIntentEvent)
    window.addEventListener(PENDING_PRINT_JOB_EVENT, handlePendingPrintJobEvent)

    if (Capacitor.isNativePlatform()) {
      const handle = await App.addListener('appStateChange', ({ isActive }) => {
        if (!isActive) return
        void (async () => {
          const gotShare = isShareIntentSupported() ? await collectSharedIntent() : false
          if (!gotShare) {
            await collectPendingPrintJob()
          }
        })()
      })

      if (unmounted) {
        void handle.remove()
      } else {
        appStateListener = handle
      }
    }

    // Only meaningful on Android, and only after a cold start launched by a share or PrintService.
    const gotShare = isShareIntentSupported() ? await collectSharedIntent() : false
    if (!gotShare && Capacitor.isNativePlatform()) {
      await collectPendingPrintJob()
    }
  })

  onUnmounted(() => {
    unmounted = true
    window.removeEventListener(SHARED_INTENT_EVENT, handleSharedIntentEvent)
    window.removeEventListener(PENDING_PRINT_JOB_EVENT, handlePendingPrintJobEvent)
    if (appStateListener) {
      void appStateListener.remove()
      appStateListener = null
    }
  })

  return { accept, collectSharedIntent, collectPendingPrintJob }
}
