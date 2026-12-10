import { useAuthStore } from "../store/auth";
import { clearAllUserData } from "../db";
import { thumbMemoryCache } from "../utils/gallery";
import { clearKey } from "../crypto/crypto";
import { clearGalleryToken, getGalleryToken } from "../utils/galleryToken";

export const BASE = "/api";

/**
 * Centralized, security-hardened API client.
 *
 * Security features:
 * - X-Requested-With header on all requests (basic CSRF protection)
 * - Full refresh-token rotation (server returns new refresh token on each refresh)
 * - Automatic token refresh on 401, with single-flight deduplication
 * - Rate-limit aware: surfaces 429 messages to the user
 * - Rejects blobs with non-2xx status even on download
 * - Never logs tokens
 */

/**
 * An HTTP error from the API, carrying the status code alongside the message.
 *
 * Subclasses `Error` and keeps `message` exactly as before, so every existing
 * `catch (err) { getErrorMessage(err) }` site is unaffected — this only *adds*
 * information that used to be thrown away.
 *
 * It exists because some non-2xx responses are not failures. A 409 from a secure
 * add means "already in that album", which is a no-op the caller should report
 * as such. The alternative was to match on the message text — a string authored
 * in Rust and compared in TypeScript, i.e. one fact derived in two languages
 * with nothing to keep them in step. Reading the status is the same information
 * without the drift.
 */
export class ApiError extends Error {
  readonly status: number;
  constructor(message: string, status: number) {
    super(message);
    this.name = "ApiError";
    this.status = status;
  }
}

/** True when `err` is an API error with the given HTTP status. */
export function isHttpStatus(err: unknown, status: number): boolean {
  return err instanceof ApiError && err.status === status;
}

/** True when `err` is a 409 Conflict — "this already exists", not a failure. */
export function isConflict(err: unknown): boolean {
  return isHttpStatus(err, 409);
}

/** Response header the server sets on every gallery-token 401 (O7). */
export const GALLERY_LOCKED_HEADER = "x-gallery-locked";

/**
 * O7: a 401 marked {@link GALLERY_LOCKED_HEADER} comes from the secure-gallery
 * gate — the unlock token is missing or expired; the ACCOUNT session is fine.
 * Refreshing the access token cannot fix it (it used to: one refresh per
 * failing secure tile), and logging out would be wrong. Drop the unlock token —
 * only if it is still the one this request sent, so a refusal of a
 * pre-renewal token can't wipe its replacement — which fires the clear
 * listeners (the Secure Gallery page drops to its password gate).
 *
 * Returns the error to throw, or null when `res` is not such a 401.
 */
async function galleryLockedError(
  res: Response,
  sentToken: string | null | undefined,
): Promise<ApiError | null> {
  if (res.status !== 401 || !res.headers.get(GALLERY_LOCKED_HEADER)) return null;
  const body = await res.json().catch(() => null) as { error?: string } | null;
  const message = body?.error || "Invalid or expired gallery token. Unlock the gallery again.";
  console.warn("[API] secure gallery token refused — locking the Secure Gallery", res.status);
  if (sentToken && getGalleryToken() === sentToken) clearGalleryToken();
  return new ApiError(message, 401);
}

// ── Single-flight refresh deduplication ──────────────────────────────────────
// If multiple requests 401 at the same time, only one refresh attempt runs.
let refreshPromise: Promise<boolean> | null = null;

export async function request<T>(
  path: string,
  options: RequestInit = {}
): Promise<T> {
  const { accessToken } = useAuthStore.getState();

  const headers: Record<string, string> = {
    ...(options.headers as Record<string, string>),
    // Basic CSRF protection — server can reject requests without this header
    "X-Requested-With": "SimplePhotos",
  };

  if (accessToken) {
    headers["Authorization"] = `Bearer ${accessToken}`;
  }

  // Attach the secure-gallery unlock token (if the user has unlocked a secure
  // album) so requests for secure-album media pass the server's gate. Harmless
  // for non-secure endpoints. Don't clobber an explicitly-provided header.
  if (!headers["X-Gallery-Token"]) {
    const gt = getGalleryToken();
    if (gt) headers["X-Gallery-Token"] = gt;
  }

  // Only set Content-Type for JSON bodies (not raw blob uploads)
  if (options.body && typeof options.body === "string") {
    headers["Content-Type"] = "application/json";
  }

  const res = await fetch(`${BASE}${path}`, { ...options, headers });

  // ── Wizard-incomplete redirect ───────────────────────────────────────────
  // The server returns 403 with `error_code: "wizard_incomplete"` for any
  // user-data endpoint while the first-run setup wizard hasn't been
  // finalized. Forward the user to step 1 of the wizard instead of bubbling
  // a confusing "Forbidden" error up into the UI.
  //
  // Skip this for the setup endpoints themselves — they're the way *out*
  // of the wizard, and a 403 from `/setup/finalize` (e.g. non-admin caller)
  // is a real error that should surface.
  if (res.status === 403 && !path.startsWith("/setup/")) {
    const cloned = res.clone();
    try {
      const body = await cloned.json();
      if (body && body.error_code === "wizard_incomplete") {
        if (typeof window !== "undefined" && window.location.pathname !== "/welcome") {
          window.location.replace("/welcome");
        }
        throw new Error("Setup wizard incomplete — redirecting to /welcome");
      }
    } catch (e) {
      // JSON parse failed or rethrew our own redirect error. Fall through
      // and let the normal `!res.ok` handler below format the message.
      if (e instanceof Error && e.message.startsWith("Setup wizard incomplete")) {
        throw e;
      }
    }
  }

  // ── Rate limiting ────────────────────────────────────────────────────────
  if (res.status === 429) {
    const retryAfter = res.headers.get("Retry-After");
    const err = await res.json().catch(() => ({ error: "Too many requests" }));
    const msg = retryAfter
      ? `${err.error || "Too many requests"}. Try again in ${retryAfter}s.`
      : err.error || "Too many requests. Please wait and try again.";
    throw new Error(msg);
  }

  const locked = await galleryLockedError(res, headers["X-Gallery-Token"]);
  if (locked) throw locked;

  // ── Automatic token refresh on 401 ──────────────────────────────────────
  // Skip refresh logic for auth endpoints — their 401s are real errors
  // (wrong password, invalid token), not expired-session indicators.
  const isAuthEndpoint = path.startsWith("/auth/");
  if (res.status === 401 && !isAuthEndpoint) {
    const refreshed = await tryRefresh();
    if (refreshed) {
      const newToken = useAuthStore.getState().accessToken;
      headers["Authorization"] = `Bearer ${newToken}`;
      const retry = await fetch(`${BASE}${path}`, { ...options, headers });

      if (retry.status === 429) {
        throw new Error("Too many requests. Please wait and try again.");
      }
      if (!retry.ok) {
        const rawText = await retry.text().catch(() => "");
        let errorMessage: string;
        try {
          const parsed = JSON.parse(rawText);
          errorMessage = parsed.error || `HTTP ${retry.status}`;
        } catch {
          errorMessage = rawText
            ? `HTTP ${retry.status}: ${rawText.substring(0, 200)}`
            : `HTTP ${retry.status}`;
        }
        // codeql[js/tainted-format-string] -- path is an internal API route, rawText is server response; neither is a user-controlled format string
        console.error(`[API] ${options.method || "GET"} ${path} failed after token refresh: ${retry.status}`, rawText.substring(0, 500)); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
        throw new Error(errorMessage);
      }
      if (retry.status === 204) return undefined as T;
      const retryText = await retry.text();
      if (!retryText) return undefined as T;
      return JSON.parse(retryText) as T;
    }
    // Refresh failed — force logout
    clearAllUserData().catch(() => {});
    thumbMemoryCache.clear();
    clearKey();
    useAuthStore.getState().logout();
    throw new Error("Session expired. Please sign in again.");
  }

  if (!res.ok) {
    const rawText = await res.text().catch(() => "");
    let errorMessage: string;
    try {
      const parsed = JSON.parse(rawText);
      errorMessage = parsed.error || `HTTP ${res.status}`;
    } catch {
      errorMessage = rawText
        ? `HTTP ${res.status}: ${rawText.substring(0, 200)}`
        : `HTTP ${res.status}`;
    }
    // codeql[js/tainted-format-string] -- path is an internal API route, rawText is server response; neither is a user-controlled format string
    console.error(`[API] ${options.method || "GET"} ${path} failed: ${res.status}`, rawText.substring(0, 500)); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
    throw new ApiError(errorMessage, res.status);
  }

  if (res.status === 204) return undefined as T;

  // Handle empty response bodies (e.g. 200 OK with no content)
  const text = await res.text();
  if (!text) return undefined as T;

  // Guard against SPA fallback returning HTML for unmatched API routes.
  // This happens when the server binary is stale or a route isn't registered.
  const contentType = res.headers.get("content-type") || "";
  if (contentType.includes("text/html") || text.trimStart().startsWith("<!")) {
    console.error(
      `[API] ${options.method || "GET"} ${path} returned HTML instead of JSON. ` +
      `The server may need to be rebuilt, or this endpoint is not registered.`
    );
    throw new Error(
      `Server returned HTML instead of JSON for ${path}. ` +
      `Please rebuild the server or check that the endpoint exists.`
    );
  }

  return JSON.parse(text) as T;
}

/**
 * Attempt to refresh the access token.
 *
 * Supports full token rotation: the server returns a NEW refresh token
 * alongside the new access token. Both are persisted.
 *
 * Uses single-flight deduplication so concurrent 401s don't cause
 * multiple refresh attempts (which would fail with revoked-token detection).
 */
export async function tryRefresh(): Promise<boolean> {
  // If a refresh is already in flight, piggyback on it
  if (refreshPromise) return refreshPromise;

  refreshPromise = (async () => {
    const { refreshToken, setTokens } = useAuthStore.getState();
    if (!refreshToken) return false;

    try {
      const res = await fetch(`${BASE}/auth/refresh`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Requested-With": "SimplePhotos",
        },
        body: JSON.stringify({ refresh_token: refreshToken }),
      });
      if (!res.ok) return false;

      const data = await res.json();
      // Server returns rotated refresh token — persist both new tokens
      const newRefresh = data.refresh_token || refreshToken;
      setTokens(data.access_token, newRefresh);
      return true;
    } catch {
      return false;
    }
  })();

  try {
    return await refreshPromise;
  } finally {
    refreshPromise = null;
  }
}

/**
 * Download raw binary data from a URL with automatic 401 token refresh.
 * Used for non-JSON endpoints (photo files, thumbnails, blobs) where the
 * standard `request()` helper can't be used because it parses JSON.
 */
export async function downloadRaw(url: string, signal?: AbortSignal): Promise<ArrayBuffer> {
  const { accessToken } = useAuthStore.getState();
  const headers: Record<string, string> = {
    "X-Requested-With": "SimplePhotos",
  };
  if (accessToken) {
    headers["Authorization"] = `Bearer ${accessToken}`;
  }
  // Secure-album gate (see request()): needed for raw blob/thumbnail downloads
  // of secure-album media.
  const gt = getGalleryToken();
  if (gt) headers["X-Gallery-Token"] = gt;

  const res = await fetch(url, { headers, signal });

  const locked = await galleryLockedError(res, gt);
  if (locked) throw locked;

  if (res.status === 401) {
    const refreshed = await tryRefresh();
    if (refreshed) {
      const newToken = useAuthStore.getState().accessToken;
      headers["Authorization"] = `Bearer ${newToken}`;
      const retry = await fetch(url, { headers, signal });
      if (!retry.ok) {
        console.error(`[API] Download ${url} failed after refresh: ${retry.status}`);
        throw new Error(`Download failed: HTTP ${retry.status}`);
      }
      return retry.arrayBuffer();
    }
    clearAllUserData().catch(() => {});
    thumbMemoryCache.clear();
    clearKey();
    useAuthStore.getState().logout();
    throw new Error("Session expired");
  }

  if (!res.ok) {
    console.error(`[API] Download ${url} failed: ${res.status}`);
    throw new Error(`Download failed: HTTP ${res.status}`);
  }
  return res.arrayBuffer();
}

/**
 * POST to an endpoint and return the response body as a Blob.
 * Handles authentication headers and automatic 401 token refresh.
 * Used for server-side render endpoints that return binary (e.g. rendered video).
 */
export async function postRaw(path: string, body: string): Promise<Blob> {
  const { accessToken } = useAuthStore.getState();
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    "X-Requested-With": "SimplePhotos",
  };
  if (accessToken) headers["Authorization"] = `Bearer ${accessToken}`;
  // Secure-album gate (see request()): server-side render endpoints operate on
  // the same secure-album media.
  const gt = getGalleryToken();
  if (gt) headers["X-Gallery-Token"] = gt;

  const doFetch = (tok: string | null) =>
    fetch(`${BASE}${path}`, {
      method: "POST",
      headers: { ...headers, ...(tok ? { Authorization: `Bearer ${tok}` } : {}) },
      body,
    });

  let res = await doFetch(accessToken);

  const locked = await galleryLockedError(res, gt);
  if (locked) throw locked;

  if (res.status === 401) {
    const refreshed = await tryRefresh();
    if (refreshed) {
      const newToken = useAuthStore.getState().accessToken;
      res = await doFetch(newToken);
    } else {
      clearAllUserData().catch(() => {});
      thumbMemoryCache.clear();
      clearKey();
      useAuthStore.getState().logout();
      throw new Error("Session expired");
    }
  }

  if (!res.ok) {
    const text = await res.text().catch(() => res.statusText);
    throw new Error(`Server render failed (${res.status}): ${text}`);
  }

  return res.blob();
}
