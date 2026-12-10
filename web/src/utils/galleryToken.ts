/**
 * Secure-gallery unlock token (client side).
 *
 * When the user unlocks their secure albums (re-entering the account
 * password), the server returns a short-lived token. The server now requires
 * that token to serve secure-album media via the generic photo/blob endpoints,
 * so it must accompany every such request:
 *
 * - `fetch()` based calls send it as the `X-Gallery-Token` header
 *   (injected centrally in `api/core.ts`).
 * - `<img>` / `<video>` `src` URLs — which cannot set headers — carry it as a
 *   `gallery_token` query parameter via {@link appendGalleryTokenParam}.
 *
 * We keep the token in `sessionStorage` (not `localStorage`) so it is scoped to
 * the tab/session and cleared when the browser session ends — appropriate for a
 * second-factor gate. It is also cleared on logout.
 *
 * Appending the token to a non-secure media URL is harmless: the server only
 * checks it for items that actually live in a secure gallery.
 */

const STORAGE_KEY = "sp_gallery_token";
/** When this tab received the stored token (`Date.now()` ms) — renewal age (O7). */
const OBTAINED_AT_KEY = "sp_gallery_token_at";

/**
 * O7 — stay unlocked while in use: the Secure Gallery page and the secure
 * viewer renew a token held this long (checked every
 * {@link GALLERY_TOKEN_CHECK_MS} while the tab is visible). A tab left hidden
 * or on another page stops renewing, so about an hour unused still locks.
 * Mirrors Android's `GalleryTokenRenewal`.
 */
export const GALLERY_TOKEN_RENEW_AFTER_MS = 10 * 60_000;
export const GALLERY_TOKEN_CHECK_MS = 60_000;

/**
 * Server-side unlock-token lifetime, in seconds. Mirrors
 * `server/src/gallery/secure_token.rs::TOKEN_TTL_SECS` (1 hour). The client
 * keeps its own copy so it can drop back to the password gate *before* the
 * server would start rejecting the token — otherwise a token that has expired
 * server-side still lives in `sessionStorage`, the page treats the user as
 * "unlocked", and every secure request 401s with no way to re-enter the
 * password.
 */
const TOKEN_TTL_SECS = 3600;

/**
 * Safety margin (seconds) subtracted from the TTL so we re-prompt a little
 * before the hard server expiry, covering request round-trip + minor clock
 * skew. Also used as the tolerance for a token that appears slightly
 * future-dated relative to the client clock.
 */
const TOKEN_SKEW_SECS = 60;

/**
 * Parse the `issued_at` unix timestamp out of a `sec_<issued_at>_<tag>` token.
 * Returns `null` for anything that isn't a well-formed token.
 */
function parseIssuedAt(token: string): number | null {
  const parts = token.split("_");
  if (parts.length < 3 || parts[0] !== "sec") return null;
  const issuedAt = Number(parts[1]);
  return Number.isFinite(issuedAt) ? issuedAt : null;
}

/**
 * True only when a persisted unlock token exists *and* is still within its
 * server-side TTL. This — not the mere presence of a token string — is what the
 * secure-album page must use to decide whether to skip the password gate.
 */
export function hasFreshGalleryToken(): boolean {
  const token = getGalleryToken();
  if (!token) return false;
  const issuedAt = parseIssuedAt(token);
  if (issuedAt === null) return false;
  const ageSecs = Date.now() / 1000 - issuedAt;
  // Reject expired tokens, and tokens dated implausibly far in the future
  // (clock skew beyond the grace window ⇒ treat as untrustworthy → re-prompt).
  return ageSecs >= -TOKEN_SKEW_SECS && ageSecs < TOKEN_TTL_SECS - TOKEN_SKEW_SECS;
}

/**
 * Whether an error thrown from a secure-gallery request is the server saying
 * the unlock token is missing/expired/invalid (HTTP 401 with one of the
 * gallery-token messages from `secure.rs::list_gallery_items`). When this is
 * true the caller should clear the token and return the user to the password
 * gate so they can re-unlock — as opposed to showing a generic failure.
 */
export function isGalleryTokenRejection(err: unknown): boolean {
  const msg = err instanceof Error ? err.message : String(err ?? "");
  return /gallery token|unlock the gallery/i.test(msg);
}

/** Persist the unlock token for the current session. */
export function setGalleryToken(token: string, nowMs: number = Date.now()): void {
  try {
    if (token) {
      sessionStorage.setItem(STORAGE_KEY, token);
      sessionStorage.setItem(OBTAINED_AT_KEY, String(nowMs));
    }
  } catch {
    /* sessionStorage unavailable (private mode quota, etc.) — non-fatal */
  }
}

/**
 * True when the stored token should be renewed now (O7). Age is measured from
 * when THIS tab received it, not from the token's server-side `issued_at`, so a
 * client clock that disagrees with the server's can't decide. A token stored
 * before this existed (no receipt time) is due at once; an expired one is due
 * too — its refused renewal is what locks the page.
 */
export function isGalleryTokenRenewDue(nowMs: number = Date.now()): boolean {
  if (!getGalleryToken()) return false;
  let obtainedAt = NaN;
  try {
    obtainedAt = Number(sessionStorage.getItem(OBTAINED_AT_KEY));
  } catch (err) {
    console.warn("[galleryToken] cannot read the token's receipt time; renewing now:", err);
  }
  if (!Number.isFinite(obtainedAt) || obtainedAt <= 0) return true;
  return nowMs - obtainedAt >= GALLERY_TOKEN_RENEW_AFTER_MS;
}

/** Read the current unlock token, or `null` if the user hasn't unlocked. */
export function getGalleryToken(): string | null {
  try {
    return sessionStorage.getItem(STORAGE_KEY);
  } catch {
    return null;
  }
}

/**
 * One renewal check (O7), used by `hooks/useGalleryTokenRenewal`. A refused
 * (expired) token is handled by `request()` — it clears the token, which drops
 * the page to its gate.
 */
export async function renewGalleryTokenIfDue(
  renew: (token: string) => Promise<{ gallery_token: string }>,
  nowMs: number = Date.now(),
): Promise<void> {
  const sent = getGalleryToken();
  if (!sent || !isGalleryTokenRenewDue(nowMs)) return;
  try {
    const res = await renew(sent);
    // A lock or a fresh unlock while the call was out wins over this answer.
    if (getGalleryToken() === sent) setGalleryToken(res.gallery_token);
  } catch (err) {
    console.warn("[galleryToken] renewal failed; the token stays valid until it expires:", err);
  }
}

/** Called whenever the unlock token is dropped — see {@link onGalleryTokenCleared}. */
type ClearListener = () => void;
const clearListeners = new Set<ClearListener>();

/**
 * Run `listener` every time the unlock token is dropped (lock, logout, a stale
 * token on mount). In-memory caches of decrypted secure media register here so
 * locking really forgets what was shown (N3). Returns an unsubscribe function.
 */
export function onGalleryTokenCleared(listener: ClearListener): () => void {
  clearListeners.add(listener);
  return () => clearListeners.delete(listener);
}

/** Drop the unlock token (on logout / lock). */
export function clearGalleryToken(): void {
  try {
    sessionStorage.removeItem(STORAGE_KEY);
    sessionStorage.removeItem(OBTAINED_AT_KEY);
  } catch {
    /* non-fatal */
  }
  for (const listener of clearListeners) {
    try {
      listener();
    } catch (err) {
      console.warn("[galleryToken] a lock listener failed:", err);
    }
  }
}

/**
 * Append `?gallery_token=…` (or `&gallery_token=…`) to a media URL when an
 * unlock token is present. No-op when the user hasn't unlocked a secure album.
 */
export function appendGalleryTokenParam(url: string): string {
  const token = getGalleryToken();
  if (!token) return url;
  const sep = url.includes("?") ? "&" : "?";
  return `${url}${sep}gallery_token=${encodeURIComponent(token)}`;
}
