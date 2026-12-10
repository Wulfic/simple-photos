/**
 * Viewer ⋮ "Open in new window" (V1).
 *
 * The viewer gets its swipe list (and album / secure context) from React
 * Router's `location.state`, which a new tab does not have. Two routes in:
 *
 * - **Regular photo** — the state is handed over through `sessionStorage`: a tab
 *   opened by `window.open` starts with a *copy* of the opener's
 *   sessionStorage (HTML spec, "copy session storage" — the same thing
 *   `App.tsx` relies on for the key flag), so the new tab can read what this
 *   tab wrote just before opening it. One key, overwritten each time, so it
 *   never accumulates; a nonce in the URL makes sure a tab only ever adopts the
 *   handoff written for it.
 * - **Secure photo** — no secure item list is written anywhere. The new tab opens
 *   the Secure Gallery page on the album with `?open=<blob>`: that page's own
 *   password gate runs first (when the unlock token is stale), then its normal
 *   `?album` restore, then it opens the viewer itself.
 */

const HANDOFF_KEY = "sp_viewer_handoff";

interface StoredHandoff {
  nonce: string;
  state: unknown;
}

function newNonce(): string {
  return Math.random().toString(36).slice(2, 10) + Date.now().toString(36);
}

/** The URL a regular photo's new window opens on. */
export function viewerWindowUrl(blobId: string, nonce: string): string {
  return `/photo/${encodeURIComponent(blobId)}?handoff=${encodeURIComponent(nonce)}`;
}

/** The URL a secure photo's new window opens on (through the secure gate). */
export function secureViewerWindowUrl(albumId: string, blobId: string): string {
  return `/secure-gallery?album=${encodeURIComponent(albumId)}&open=${encodeURIComponent(blobId)}`;
}

/**
 * Write the handoff for a new viewer window and return its nonce. A storage
 * failure (quota — a very long swipe list — or storage disabled) is logged and
 * returns null: the window still opens, on the one photo, without a swipe list.
 */
export function writeViewerHandoff(state: unknown): string | null {
  const nonce = newNonce();
  try {
    sessionStorage.setItem(HANDOFF_KEY, JSON.stringify({ nonce, state } satisfies StoredHandoff));
    return nonce;
  } catch (err) {
    console.error("[viewerWindow] could not store the viewer handoff — new window opens without a swipe list", err);
    return null;
  }
}

/**
 * The state handed to THIS tab under [nonce], or null. Consumes it, so a reload
 * or a second tab with a stale URL can't adopt it again.
 */
export function takeViewerHandoff(nonce: string): unknown {
  let raw: string | null;
  try {
    raw = sessionStorage.getItem(HANDOFF_KEY);
  } catch (err) {
    console.error("[viewerWindow] could not read the viewer handoff", err);
    return null;
  }
  if (!raw) return null;
  let parsed: StoredHandoff;
  try {
    parsed = JSON.parse(raw) as StoredHandoff;
  } catch (err) {
    console.error("[viewerWindow] viewer handoff is not valid JSON — ignoring it", err);
    sessionStorage.removeItem(HANDOFF_KEY);
    return null;
  }
  if (parsed.nonce !== nonce) return null;
  sessionStorage.removeItem(HANDOFF_KEY);
  return parsed.state ?? null;
}

/** Open a tab on [url]. False (logged) when the browser blocked it. */
function openTab(url: string): boolean {
  const w = window.open(url, "_blank");
  if (!w) {
    console.error(`[viewerWindow] the browser blocked the new window for ${url}`);
    return false;
  }
  return true;
}

/** Open a regular photo's viewer, with this viewer's [state], in a new tab. */
export function openViewerInNewWindow(blobId: string, state: unknown): boolean {
  const nonce = writeViewerHandoff(state);
  return openTab(nonce ? viewerWindowUrl(blobId, nonce) : `/photo/${encodeURIComponent(blobId)}`);
}

/** Open a secure photo in a new tab — through the Secure Gallery's gate. */
export function openSecureViewerInNewWindow(albumId: string, blobId: string): boolean {
  return openTab(secureViewerWindowUrl(albumId, blobId));
}
