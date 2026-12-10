/**
 * Which page a `/secure-gallery?album=…&open=<blob>` link opens the viewer on
 * (V1 — a secure photo opened in a new window). Mirrors Android's
 * `SecureDeepLink.pageFor`.
 *
 * The viewer pages over the bursts-collapsed list, so a link to a burst frame
 * (the burst strip can show any frame) lands on its burst's cover page.
 */
interface DeepLinkItem {
  blob_id: string;
  burst_id?: string | null;
}

export function secureOpenIndex<T extends DeepLinkItem>(
  displayItems: readonly T[],
  allItems: readonly T[],
  blobId: string,
): number | null {
  const direct = displayItems.findIndex((i) => i.blob_id === blobId);
  if (direct >= 0) return direct;
  const burst = allItems.find((i) => i.blob_id === blobId)?.burst_id;
  if (!burst) return null;
  const cover = displayItems.findIndex((i) => i.burst_id === burst);
  return cover >= 0 ? cover : null;
}
