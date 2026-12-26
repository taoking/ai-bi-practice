// File downloads (PRD US-97): the name in `Content-Disposition`, and saving a Blob.

/** Longer than any name the backend sends, short enough for every file system. */
const MAX_BASE_LENGTH = 120
/** A browser may still be reading the Blob for a while after the click. */
const REVOKE_DELAY_MS = 60_000

/** Not allowed in file names on some system. */
const RESERVED = new Set([...'<>:"/\\|?*'])

/** Also control characters, those that reverse the reading direction included, and halves of a surrogate pair. */
function isUnsafe(char: string): boolean {
  return RESERVED.has(char) || /[\p{Cc}\p{Bidi_Control}\p{Zl}\p{Zp}\p{Cs}]/u.test(char)
}

function decodeExtValue(raw: string): string | undefined {
  const m = /^utf-8'[^']*'(.*)$/i.exec(raw)
  if (!m) return undefined
  try {
    return decodeURIComponent(m[1])
  } catch {
    return undefined
  }
}

/** RFC 6266: `filename*` (RFC 5987, UTF-8) first, then `filename`. `undefined` when neither can be read. */
export function filenameFromContentDisposition(header: string | null): string | undefined {
  if (!header) return undefined
  const params = new Map<string, string>()
  // A quoted value may contain `;` and `filename*=`, so the header cannot be split first.
  for (const m of header.matchAll(/;\s*([\w!#$%&'*+.^`|~-]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;"\s]*))/g)) {
    const key = m[1].toLowerCase()
    if (!params.has(key)) params.set(key, m[2] !== undefined ? m[2].replace(/\\(.)/g, '$1') : m[3])
  }
  const extended = params.get('filename*')
  return (extended && decodeExtValue(extended)) || params.get('filename') || undefined
}

/** `name` as a safe file name that ends in `extension` (with dot); `fallback` is used when nothing is left of it. */
export function toSafeFilename(name: string, extension: string, fallback: string): string {
  const base = name.toLowerCase().endsWith(extension) ? name.slice(0, -extension.length) : name
  const clean = Array.from(base, (c) => (isUnsafe(c) ? ' ' : c))
    .slice(0, MAX_BASE_LENGTH)
    .join('')
    .replace(/^[\s.]+|[\s.]+$/g, '')
  return (clean || fallback) + extension
}

/** Hands the file to the browser's download and frees the object URL afterwards. */
export function saveBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob)
  try {
    const link = document.createElement('a')
    link.href = url
    link.download = filename
    link.style.display = 'none'
    document.body.append(link)
    link.click()
    link.remove()
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), REVOKE_DELAY_MS)
  }
}
