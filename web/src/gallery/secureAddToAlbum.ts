/**
 * Add secure items to another SECURE album (#43 push; an add, not a move, since
 * Z1). The one add path behind the Secure Gallery page's selection bar and the
 * viewer's ⋮ "Add to album" (V2). Moved out of `pages/SecureGallery.tsx` so the
 * viewer calls the same code rather than a copy.
 *
 * Secure albums only: a secured photo filed into a regular album would be back
 * in the regular library — the opposite of what Secure is for.
 */
import { api } from "../api/client";
import { isConflict } from "../api/core";
import type { AddableSecureItem } from "./secureMovePicker";
import { expandSecureSelection, planSecureAddsToTarget } from "./secureMovePicker";

export interface SecureAddResult {
  added: number;
  /** 409s — the server saying "already in that album". A no-op, not a failure. */
  already: number;
  failed: number;
}

type AddItemFn = (galleryId: string, blobId: string) => Promise<unknown>;

/**
 * Add the tiles `selectedIds` of `pool` to `targetGalleryId`. A burst tile
 * carries every frame; each add is isolated so one failure never aborts the
 * rest; a 409 is counted as `already`.
 */
export async function addSecureItemsTo(
  targetGalleryId: string,
  pool: AddableSecureItem[],
  selectedIds: Iterable<string>,
  addItem: AddItemFn = (g, b) => api.secureGalleries.addItem(g, b),
): Promise<SecureAddResult> {
  const expanded = expandSecureSelection(pool, selectedIds);
  const adds = planSecureAddsToTarget(pool, expanded);
  let added = 0;
  let already = 0;
  let failed = 0;
  for (const ad of adds) {
    try {
      await addItem(targetGalleryId, ad.blobId);
      added++;
    } catch (err) {
      if (isConflict(err)) {
        already++;
      } else {
        console.error("[secureAddToAlbum] add to album failed", ad.itemId, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
        failed++;
      }
    }
  }
  return { added, already, failed };
}

/** The user-facing summary of an add: a success line, an error line, or both. */
export function secureAddSummary(
  r: SecureAddResult,
  targetName: string,
): { success?: string; error?: string } {
  const out: { success?: string; error?: string } = {};
  if (r.added > 0) out.success = `Added ${r.added} item${r.added !== 1 ? "s" : ""} to "${targetName}".`;
  else if (r.already > 0 && r.failed === 0) out.success = `Those photos are already in "${targetName}".`;
  if (r.failed > 0) out.error = `${r.failed} item${r.failed !== 1 ? "s" : ""} couldn't be added.`;
  return out;
}

/**
 * Which album picker the viewer's ⋮ "Add to album" opens (V2), or null for no
 * menu item. THE rule this exists to pin: a photo viewed from Secure only ever
 * gets the secure-album picker — a regular album would put it back in the
 * regular library. No item resolved (yet) ⇒ nothing, never a fallback to the
 * regular picker. A backup server is read-only ⇒ nothing.
 */
export function viewerAddPicker(opts: {
  secureGallery: boolean;
  hasSecureItem: boolean;
  isBackupServer: boolean;
}): "regular" | "secure" | null {
  if (opts.isBackupServer) return null;
  if (opts.secureGallery) return opts.hasSecureItem ? "secure" : null;
  return "regular";
}
