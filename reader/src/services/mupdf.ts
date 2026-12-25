/**
 * Route P1: Single-engine MuPDF WASM loader shared by the raster worker and metadata importer.
 */
export async function initMupdf() {
  return (await import('mupdf')).default
}
