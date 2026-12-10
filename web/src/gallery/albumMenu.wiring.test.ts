import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

/**
 * Q4: every opened album has a ⋮ menu with Slideshow; user albums add Rename /
 * Set cover / Delete. The pages can't be rendered here (node-only vitest), so
 * this guards the wiring: each album screen renders the shared AlbumMenu with
 * its own kind and a Slideshow handler, the album list honours the chosen
 * cover, and the secure slideshow never caches decrypted bytes.
 */
const here = dirname(fileURLToPath(import.meta.url));
const read = (rel: string) => readFileSync(join(here, rel), "utf8");

describe("album ⋮ menu wiring (Q4)", () => {
  it.each([
    ["../pages/albumDetail/RegularAlbumView.tsx", "user"],
    ["../pages/albumDetail/SmartAlbumView.tsx", "smart"],
    ["../pages/albumDetail/SmartAlbumDetail.tsx", "smart"],
  ])("%s renders AlbumMenu as %s with a Slideshow entry", (file, kind) => {
    const src = read(file);
    expect(src).toContain("<AlbumMenu");
    expect(src).toContain(`albumMenuItems("${kind}"`);
    expect(src).toMatch(/slideshow: \(\) => slideshow\.start\(0\)/);
  });

  it("the Secure album menu covers all three secure kinds and its actions", () => {
    const src = read("../pages/SecureGallery.tsx");
    expect(src).toContain("albumMenuItems(menuKind");
    for (const k of ['"secure-album"', '"secure-library"', '"secure-smart"']) expect(src).toContain(k);
    expect(src).toMatch(/slideshow: \(\) => slideshow\.start\(0\)/);
    expect(src).toContain("api.secureGalleries.update(gallery.id, { name })");
    expect(src).toContain("api.secureGalleries.update(gallery.id, { cover_item_id: item.id })");
    expect(src).toContain("delete: () => setPendingDelete(selectedGallery)");
  });

  it("the secure slideshow does not persist decrypted photos", () => {
    const src = read("../pages/SecureGallery.tsx");
    expect(src).toContain("<SlideshowHost slideshow={slideshow} persist={false} />");
    const slideshow = read("../components/viewer/Slideshow.tsx");
    // `persist={false}` reaches the fullPhotoStore as a secure context (Q13),
    // which neither reads nor writes `fullPhotos`.
    expect(slideshow).toContain("readFullPhoto(currentBlobId, { secure: !persist })");
    expect(slideshow).toContain("{ secure: !persist, libraryRow: dbCached !== undefined }");
  });

  it("the shared album renders AlbumMenu as owner or member, with Slideshow + Delete / Leave (Q12b)", () => {
    const src = read("../pages/SharedAlbumDetail.tsx");
    expect(src).toContain("<AlbumMenu");
    expect(src).toContain('albumMenuItems(isOwner ? "shared-owner" : "shared-member"');
    expect(src).toMatch(/slideshow: \(\) => slideshow\.start\(0\)/);
    expect(src).toMatch(/leave: \(\) =>/);
    expect(src).toMatch(/delete: \(\) =>/);
    // Its slideshow reads the server's file route, never the IDB photo cache.
    expect(src).toMatch(/<SlideshowHost slideshow=\{slideshow\} remoteUrl=\{/);
  });

  it("a regular album no longer creates an (empty) shared album (Q12b)", () => {
    const src = read("../pages/albumDetail/RegularAlbumView.tsx");
    expect(src).not.toContain("api.sharing.createAlbum");
    expect(src).not.toContain("share: () =>");
  });

  it("a tile tap sets the cover while picking, on both album screens", () => {
    expect(read("../pages/albumDetail/RegularAlbumView.tsx")).toMatch(/if \(pickingCover\) \{\s*void setCover\(photo\)/);
    expect(read("../pages/SecureGallery.tsx")).toMatch(/pickingCover\s*\?\s*void setSecureCover\(item\)/);
  });

  it("the album list card shows the chosen cover before the first photo", () => {
    const src = read("../pages/Albums.tsx");
    expect(src).toContain("albumCoverCandidates(album)");
    expect(src).not.toContain("const firstBlobId = album.photoBlobIds[0]");
  });
});
