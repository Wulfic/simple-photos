/**
 * Keep the secure-gallery unlock token alive while the user is in the Secure
 * Gallery (O7). The server's token dies one hour after issue; without renewal
 * an hour-long session ended in 401s on every secure tile.
 *
 * Renews only while `active` (the Secure Gallery page, or the viewer showing a
 * secure photo) AND the tab is visible: a hidden or abandoned tab stops
 * renewing, so about an hour unused still locks. Becoming visible again checks
 * at once, before the page's next request uses the token.
 */
import { useEffect } from "react";
import { api } from "../api/client";
import { GALLERY_TOKEN_CHECK_MS, renewGalleryTokenIfDue } from "../utils/galleryToken";

export function useGalleryTokenRenewal(active: boolean): void {
  useEffect(() => {
    if (!active) return;
    const tick = () => {
      if (document.visibilityState !== "visible") return;
      void renewGalleryTokenIfDue(api.secureGalleries.renew);
    };
    tick();
    const timer = window.setInterval(tick, GALLERY_TOKEN_CHECK_MS);
    document.addEventListener("visibilitychange", tick);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener("visibilitychange", tick);
    };
  }, [active]);
}
