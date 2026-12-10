/**
 * Is this thumbnail an animated GIF? (N3, TODO §4e)
 *
 * A grid tile animates a GIF from its thumbnail when the thumbnail itself
 * animates, and downloads the full GIF only when it does not. Secure tiles
 * could never tell: the MIME came from an IndexedDB row that securing deletes,
 * so every one of the 2,702 secure GIFs downloaded its full file on top of the
 * thumbnail. The decrypted bytes already say what they are, so ask them.
 *
 * Animated = a GIF header plus a looping application extension (NETSCAPE2.0,
 * or its ANIMEXTS1.0 alias). Every multi-frame GIF ffmpeg writes with
 * `-loop 0` carries one, which is how the server makes animated thumbnails; a
 * single-frame GIF (the static fallback) does not. The extension sits right
 * after the global colour table (≤ 13 + 768 bytes), so a short prefix suffices.
 */

const SCAN_BYTES = 4096;
const GIF87 = [0x47, 0x49, 0x46, 0x38, 0x37, 0x61]; // "GIF87a"
const GIF89 = [0x47, 0x49, 0x46, 0x38, 0x39, 0x61]; // "GIF89a"
const LOOP_MARKERS = ["NETSCAPE2.0", "ANIMEXTS1.0"].map((s) =>
  Array.from(s, (c) => c.charCodeAt(0)),
);

function startsWith(bytes: Uint8Array, sig: number[], at = 0): boolean {
  if (bytes.length < at + sig.length) return false;
  for (let i = 0; i < sig.length; i++) if (bytes[at + i] !== sig[i]) return false;
  return true;
}

/** Whether `data` starts with a GIF header at all. */
export function isGif(data: ArrayBuffer | Uint8Array): boolean {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  return startsWith(bytes, GIF89) || startsWith(bytes, GIF87);
}

/** Whether `data` is a GIF that loops — i.e. one a tile can animate directly. */
export function isAnimatedGif(data: ArrayBuffer | Uint8Array): boolean {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  if (!isGif(bytes)) return false;
  const end = Math.min(bytes.length, SCAN_BYTES);
  for (let i = 13; i < end; i++) {
    for (const marker of LOOP_MARKERS) {
      if (bytes[i] === marker[0] && startsWith(bytes, marker, i)) return true;
    }
  }
  return false;
}
