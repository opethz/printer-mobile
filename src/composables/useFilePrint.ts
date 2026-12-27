import { ref, shallowRef, computed } from 'vue'
import { usePrinterStore } from '@/stores/printer'
import { useSettingsStore } from '@/stores/settings'
import { useIncomingStore } from '@/stores/incoming'
import { useBluetoothService } from '@/composables/useBluetooth'
import { usePaperColumns } from '@/composables/usePaper'
import { usePrintService } from '@/composables/usePrint'
import { createEncoder } from '@/services/escpos/EscPosEncoder'
import type { IncomingJob } from '@/services/share/incoming'
import {
  pickFile,
  loadImageFromBlob,
  resizeImage,
  formatFileSize,
  imageDataToThermalFormat,
  readTextFromBlob,
  type SelectedFile
} from '@/services/file/FileService'
import {
  loadPdf,
  getAllThumbnails,
  renderPageFull,
  destroyDocument
} from '@/services/file/PdfRenderer'

export interface PageItem {
  pageNum: number
  thumbnail: string
  selected: boolean
  width: number
  height: number
}

const INTER_PAGE_DELAY_80MM_MS = 3000
const INTER_PAGE_DELAY_58MM_MS = 1500

// Persistent session state shared across route transitions so leaving FilePrintView to
// connect a printer never drops the loaded document, thumbnails, or PDF handle.
const selectedFile = shallowRef<SelectedFile | null>(null)
const pages = ref<PageItem[]>([])
const textContent = ref('')
const unmappedCharacters = ref<string[]>([])
const isLoading = ref(false)
const loadingMessage = ref('')
const isPrinting = ref(false)
const printProgress = ref({ current: 0, total: 0 })
const printStatus = ref('')
const error = ref<string | null>(null)
const activeIncomingJob = shallowRef<IncomingJob | null>(null)
const autoPrintCompletedJob = shallowRef<IncomingJob | null>(null)
let printAbortController: AbortController | null = null
let interPageTimer: ReturnType<typeof setTimeout> | null = null

function clearInterPageTimer() {
  if (interPageTimer !== null) {
    clearTimeout(interPageTimer)
    interPageTimer = null
  }
}

function waitForInterPageDelay(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise<void>((resolve, reject) => {
    if (signal?.aborted) {
      reject(new DOMException('Print cancelled', 'AbortError'))
      return
    }

    const onAbort = () => {
      clearInterPageTimer()
      reject(new DOMException('Print cancelled', 'AbortError'))
    }

    signal?.addEventListener('abort', onAbort, { once: true })

    interPageTimer = setTimeout(() => {
      interPageTimer = null
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
  })
}

export function useFilePrint() {
  const printerStore = usePrinterStore()
  const settingsStore = useSettingsStore()
  const incomingStore = useIncomingStore()
  const { write } = useBluetoothService()
  const { printTextDocument } = usePrintService()
  const columns = usePaperColumns()

  // Computed
  const isTextFile = computed(() => selectedFile.value?.type === 'text')
  const selectedPages = computed(() => pages.value.filter(p => p.selected))
  const selectedCount = computed(() => selectedPages.value.length)
  const hasFile = computed(() => selectedFile.value !== null)
  const canPrint = computed(() => {
    if (!hasFile.value || isPrinting.value || !printerStore.isConnected) return false
    // Text has no page selection to make, so a non-empty body is the only requirement.
    if (isTextFile.value) return textContent.value.trim().length > 0
    return selectedCount.value > 0
  })
  const fileInfo = computed(() => {
    if (!selectedFile.value) return null
    return {
      name: selectedFile.value.name,
      type: selectedFile.value.type,
      size: formatFileSize(selectedFile.value.size)
    }
  })

  /**
   * Open file picker and load file
   */
  async function selectFile() {
    error.value = null

    try {
      const file = await pickFile()
      if (!file) return

      // Picking a new file explicitly replaces any active incoming job.
      incomingStore.clearJob()
      activeIncomingJob.value = null
      autoPrintCompletedJob.value = null
      await loadFile(file)
    } catch (err) {
      error.value = err instanceof Error ? err.message : 'Failed to select file'
      console.error('[useFilePrint] Error selecting file:', err)
    }
  }

  /**
   * Load file (can be called from file picker or share intent)
   */
  async function loadFile(file: SelectedFile) {
    isLoading.value = true
    loadingMessage.value = 'Loading file...'
    error.value = null
    pages.value = []
    textContent.value = ''
    unmappedCharacters.value = []
    selectedFile.value = file

    try {
      if (file.type === 'pdf') {
        await loadPdfFile(file)
      } else if (file.type === 'text') {
        await loadTextFile(file)
      } else {
        await loadImageFile(file)
      }
    } catch (err) {
      error.value = err instanceof Error ? err.message : 'Failed to load file'
      selectedFile.value = null
      console.error('[useFilePrint] Error loading file:', err)
    } finally {
      isLoading.value = false
      loadingMessage.value = ''
    }
  }

  /**
   * Load PDF file and generate thumbnails
   */
  async function loadPdfFile(file: SelectedFile) {
    loadingMessage.value = 'Loading PDF...'
    await loadPdf(file.blob)

    loadingMessage.value = 'Generating previews...'
    const thumbnails = await getAllThumbnails(150, (current, total) => {
      loadingMessage.value = `Generating preview ${current}/${total}...`
    })

    pages.value = thumbnails.map(t => ({
      pageNum: t.pageNum,
      thumbnail: t.dataUrl,
      selected: true, // Select all by default
      width: t.width,
      height: t.height
    }))
  }

  /**
   * Load a plain text file.
   *
   * No thumbnails: text is sent as ESC/POS text rather than rasterised, so it stays sharp
   * and costs a fraction of the bytes an image of the same page would.
   */
  async function loadTextFile(file: SelectedFile) {
    loadingMessage.value = 'Reading text...'
    textContent.value = await readTextFromBlob(file.blob)
  }

  /**
   * Load image file
   */
  async function loadImageFile(file: SelectedFile) {
    loadingMessage.value = 'Loading image...'
    const img = await loadImageFromBlob(file.blob)

    // Create thumbnail
    const canvas = document.createElement('canvas')
    const maxWidth = 150
    const scale = maxWidth / img.width
    canvas.width = maxWidth
    canvas.height = Math.round(img.height * scale)

    const ctx = canvas.getContext('2d')!
    ctx.drawImage(img, 0, 0, canvas.width, canvas.height)

    pages.value = [{
      pageNum: 1,
      thumbnail: canvas.toDataURL('image/jpeg', 0.7),
      selected: true,
      width: canvas.width,
      height: canvas.height
    }]
  }

  /**
   * Toggle page selection
   */
  function togglePage(pageNum: number) {
    const page = pages.value.find(p => p.pageNum === pageNum)
    if (page) {
      page.selected = !page.selected
    }
  }

  /**
   * Select all pages
   */
  function selectAllPages() {
    pages.value.forEach(p => p.selected = true)
  }

  /**
   * Deselect all pages
   */
  function deselectAllPages() {
    pages.value.forEach(p => p.selected = false)
  }

  /**
   * Cancel an active multi-page print job and clear any pending inter-page delay timer.
   */
  function cancelPrint() {
    clearInterPageTimer()
    if (printAbortController) {
      printAbortController.abort()
      printAbortController = null
    }
  }

  /**
   * Print selected pages, or the text body when a text file is loaded.
   *
   * Returns whether everything was handed to the printer. Callers that own a queued job need
   * this: clearing the job on a failed print would silently destroy the user's document.
   */
  async function printSelected(): Promise<boolean> {
    if (!canPrint.value || !selectedFile.value) return false

    cancelPrint()
    const controller = new AbortController()
    printAbortController = controller

    isPrinting.value = true
    printStatus.value = ''
    error.value = null

    try {
      if (isTextFile.value) {
        printProgress.value = { current: 1, total: 1 }
        const result = await printTextDocument(textContent.value)
        unmappedCharacters.value = result.unmapped
        return true
      }

      printProgress.value = { current: 0, total: selectedCount.value }
      await printRasterPages(controller.signal)
      return true
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') {
        error.value = 'Print cancelled'
        console.log('[useFilePrint] Print cancelled by user')
        return false
      }
      error.value = err instanceof Error ? err.message : 'Print failed'
      console.error('[useFilePrint] Print error:', err)
      return false
    } finally {
      clearInterPageTimer()
      if (printAbortController === controller) {
        printAbortController = null
      }
      isPrinting.value = false
      printProgress.value = { current: 0, total: 0 }
      printStatus.value = ''
    }
  }

  /**
   * Print the selected PDF pages / image as dithered raster.
   */
  async function printRasterPages(signal: AbortSignal) {
    if (!selectedFile.value) return

    const is80mm = settingsStore.settings.defaultPaperWidth === 80
    const paperWidth = is80mm ? 576 : 384 // dots
    const interPageDelayMs = is80mm ? INTER_PAGE_DELAY_80MM_MS : INTER_PAGE_DELAY_58MM_MS
    const pagesToPrint = [...selectedPages.value]

    for (const [index, page] of pagesToPrint.entries()) {
      if (signal.aborted) {
        throw new DOMException('Print cancelled', 'AbortError')
      }
      if (!printerStore.isConnected) {
        throw new Error('Printer disconnected')
      }
      if (!page) continue

      printProgress.value.current = index + 1
      printStatus.value = ''

      let imageData: ImageData

      if (selectedFile.value.type === 'pdf') {
        // Render PDF page at full resolution
        imageData = await renderPageFull(page.pageNum, paperWidth)
      } else {
        // Resize image to paper width
        const img = await loadImageFromBlob(selectedFile.value.blob)
        imageData = resizeImage(img, paperWidth)
      }

      // Convert to thermal printer format (1-bit dithered)
      const thermalData = imageDataToThermalFormat(imageData, {
        dither: false,
        threshold: 175
      })

      // Encode and print
      const encoder = createEncoder()
      encoder.initialize()
      encoder.image(thermalData.data, thermalData.width, thermalData.height)
      encoder.feed(3)

      // Add cut between pages (except last)
      if (index < pagesToPrint.length - 1 && settingsStore.settings.autoCut) {
        encoder.cut()
      }

      await write(encoder.encode())

      // Wait between pages so printers with smaller buffers (e.g. Clabel CT320B)
      // finish burning the previous label before receiving the next raster payload.
      if (index < pagesToPrint.length - 1) {
        if (!printerStore.isConnected) {
          throw new Error('Printer disconnected')
        }
        printStatus.value = `Menunggu printer... (${index + 1}/${pagesToPrint.length})`
        await waitForInterPageDelay(interPageDelayMs, signal)
      }
    }

    if (signal.aborted) {
      throw new DOMException('Print cancelled', 'AbortError')
    }

    // Final cut if enabled
    if (settingsStore.settings.autoCut) {
      const encoder = createEncoder()
      encoder.feed(settingsStore.settings.feedLinesAfterPrint)
      encoder.cut()
      await write(encoder.encode())
    }

    console.log('[useFilePrint] Print complete')
  }

  /**
   * Clear current file explicitly (or when an autoPrint job completed successfully).
   */
  async function clearFile() {
    cancelPrint()
    selectedFile.value = null
    pages.value = []
    textContent.value = ''
    unmappedCharacters.value = []
    error.value = null
    activeIncomingJob.value = null
    autoPrintCompletedJob.value = null
    await destroyDocument()
  }

  function setActiveIncomingJob(job: IncomingJob | null) {
    activeIncomingJob.value = job
  }

  function markAutoPrintCompleted(job: IncomingJob | null) {
    autoPrintCompletedJob.value = job
  }

  return {
    // State
    selectedFile,
    pages,
    textContent,
    unmappedCharacters,
    isLoading,
    loadingMessage,
    isPrinting,
    printProgress,
    printStatus,
    error,
    activeIncomingJob,
    autoPrintCompletedJob,

    // Computed
    isTextFile,
    columns,
    selectedPages,
    selectedCount,
    hasFile,
    canPrint,
    fileInfo,

    // Methods
    selectFile,
    loadFile,
    togglePage,
    selectAllPages,
    deselectAllPages,
    printSelected,
    cancelPrint,
    clearFile,
    setActiveIncomingJob,
    markAutoPrintCompleted
  }
}
