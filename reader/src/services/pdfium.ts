/**
 * Route P1: @embedpdf/pdfium WASM has been retired.
 * This module re-exports the pure zero-WASM geometry helpers from `pdfGeometry.ts`
 * so existing callers stay cleanly typed while MuPDF Worker owns all PDF parsing & rendering.
 */
export {
  buildLines,
  hitBoundary,
  rangeRects,
  rangeText,
  textRuns,
  wordRange,
  type PdmLink,
  type PdmOutline,
  type PdmPage,
  type PdfSearchHit,
  type SelRect,
  type TextLine,
  type TextModel,
} from './pdfGeometry.ts'
