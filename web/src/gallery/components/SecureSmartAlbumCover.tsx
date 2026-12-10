/**
 * SecureSmartAlbumCover — cover thumbnail for a built-in secure smart album.
 *
 * Takes the cover item directly from the already-fetched aggregate
 * `/galleries/secure/items` feed and issues no extra request. Secure items have
 * no IndexedDB row (securing deletes it), so there is nothing local to consult.
 */
import { SecureCoverImg } from "./SecureAlbumCover";
import type { SecureGalleryItem } from "../../api/galleries";

export default function SecureSmartAlbumCover({ item }: { item: SecureGalleryItem }) {
  return (
    <SecureCoverImg blobId={item.blob_id} thumbBlobId={item.encrypted_thumb_blob_id ?? undefined} />
  );
}
