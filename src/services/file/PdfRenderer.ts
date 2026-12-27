import * as pdfjsLib from 'pdfjs-dist'
import workerSrc from 'pdfjs-dist/build/pdf.worker.min.mjs?url'

pdfjsLib.GlobalWorkerOptions.workerSrc = workerSrc

export interface PdfDocument {
  numPages: number
  getPage: (pageNum: number) => Promise<PdfPage>
  destroy: () => void
}

export interface PdfPage {
  pageNumber: number
  getViewport: (options: { scale: number }) => { width: number; height: number }
  render: (options: {
    canvasContext: CanvasRenderingContext2D
    viewport: { width: number; height: number; scale: number }
  }) => { promise: Promise<void> }
}

export interface PageThumbnail {
  pageNum: number
  dataUrl: string
  width: number
  height: number
}

let loadedDocument: pdfjsLib.PDFDocumentProxy | null = null

export async function loadPdf(blob: Blob): Promise<{ numPages: number }> {
  if (loadedDocument) {
    await loadedDocument.destroy()
    loadedDocument = null
  }

  const arrayBuffer = await blob.arrayBuffer()
  const loadingTask = pdfjsLib.getDocument({ data: arrayBuffer })
  loadedDocument = await loadingTask.promise

  console.log('[PdfRenderer] Loaded PDF with', loadedDocument.numPages, 'pages')

  return {
    numPages: loadedDocument.numPages
  }
}

export async function getPageThumbnail(
  pageNum: number,
  maxWidth: number = 150
): Promise<PageThumbnail> {
  if (!loadedDocument) {
    throw new Error('No PDF loaded')
  }

  const page = await loadedDocument.getPage(pageNum)
  const viewport = page.getViewport({ scale: 1 })

  const scale = maxWidth / viewport.width
  const scaledViewport = page.getViewport({ scale })

  const canvas = document.createElement('canvas')
  canvas.width = scaledViewport.width
  canvas.height = scaledViewport.height

  const ctx = canvas.getContext('2d')!

  const renderContext = {
    canvasContext: ctx,
    viewport: scaledViewport,
    canvas: canvas
  }
  await page.render(renderContext as Parameters<typeof page.render>[0]).promise

  return {
    pageNum,
    dataUrl: canvas.toDataURL('image/jpeg', 0.7),
    width: scaledViewport.width,
    height: scaledViewport.height
  }
}

export async function getAllThumbnails(
  maxWidth: number = 150,
  onProgress?: (current: number, total: number) => void
): Promise<PageThumbnail[]> {
  if (!loadedDocument) {
    throw new Error('No PDF loaded')
  }

  const thumbnails: PageThumbnail[] = []
  const numPages = loadedDocument.numPages

  for (let i = 1; i <= numPages; i++) {
    const thumbnail = await getPageThumbnail(i, maxWidth)
    thumbnails.push(thumbnail)
    onProgress?.(i, numPages)
  }

  return thumbnails
}

export async function renderPageFull(
  pageNum: number,
  targetWidth: number
): Promise<ImageData> {
  if (!loadedDocument) {
    throw new Error('No PDF loaded')
  }

  const page = await loadedDocument.getPage(pageNum)
  const viewport = page.getViewport({ scale: 1 })

  const renderWidth = targetWidth * 2
  const scale = renderWidth / viewport.width
  const scaledViewport = page.getViewport({ scale })

  const rawCanvas = document.createElement('canvas')
  rawCanvas.width = Math.round(scaledViewport.width)
  rawCanvas.height = Math.round(scaledViewport.height)

  const rawCtx = rawCanvas.getContext('2d')!
  rawCtx.fillStyle = 'white'
  rawCtx.fillRect(0, 0, rawCanvas.width, rawCanvas.height)

  await page.render({
    canvasContext: rawCtx,
    viewport: scaledViewport,
    canvas: rawCanvas
  } as Parameters<typeof page.render>[0]).promise

  const { width: w, height: h, data } = rawCtx.getImageData(0, 0, rawCanvas.width, rawCanvas.height)
  let minX = w
  let maxX = -1

  for (let y = 0; y < h; y++) {
    const rowOffset = y * w * 4
    for (let x = 0; x < w; x++) {
      const i = rowOffset + x * 4
      const r = data[i] ?? 255
      const g = data[i + 1] ?? 255
      const b = data[i + 2] ?? 255
      if (r < 245 || g < 245 || b < 245) {
        if (x < minX) minX = x
        if (x > maxX) maxX = x
      }
    }
  }

  const pad = 4
  const cropLeft = maxX > minX ? Math.max(0, minX - pad) : 0
  const cropRight = maxX > minX ? Math.min(w - 1, maxX + pad) : w - 1
  const cropWidth = cropRight - cropLeft + 1

  const finalHeight = Math.max(1, Math.round(targetWidth * (h / cropWidth)))
  const outCanvas = document.createElement('canvas')
  outCanvas.width = targetWidth
  outCanvas.height = finalHeight

  const outCtx = outCanvas.getContext('2d')!
  outCtx.fillStyle = 'white'
  outCtx.fillRect(0, 0, targetWidth, finalHeight)
  outCtx.drawImage(rawCanvas, cropLeft, 0, cropWidth, h, 0, 0, targetWidth, finalHeight)

  console.log('[PdfRenderer] Rendered page', pageNum, 'cropped', cropWidth, '->', targetWidth, 'x', finalHeight)
  return outCtx.getImageData(0, 0, targetWidth, finalHeight)
}

export function getPageCount(): number {
  return loadedDocument?.numPages ?? 0
}

export async function destroyDocument(): Promise<void> {
  if (loadedDocument) {
    await loadedDocument.destroy()
    loadedDocument = null
    console.log('[PdfRenderer] Document destroyed')
  }
}