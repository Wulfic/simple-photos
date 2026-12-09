import { readdirSync, readFileSync, statSync } from "node:fs";
import { dirname, join, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

/**
 * Q13: decrypted SECURE photos never reach IndexedDB. The hooks and pages that
 * load full photos can't be rendered here (node-only vitest), so this guards
 * the wiring: every `fullPhotos` write and read goes through `fullPhotoStore`
 * (which refuses secure ones), and the Viewer tells it when it is secure.
 */
const here = dirname(fileURLToPath(import.meta.url));
const srcRoot = join(here, "../..");
const read = (rel: string) => readFileSync(join(srcRoot, rel), "utf8");

function sourceFiles(dir: string): string[] {
  return readdirSync(dir).flatMap((name) => {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) return sourceFiles(path);
    return /\.tsx?$/.test(name) && !/\.test\.tsx?$/.test(name) ? [path] : [];
  });
}

describe("fullPhotos wiring (Q13)", () => {
  it("nothing outside fullPhotoStore writes or reads full photos directly", () => {
    const offenders = sourceFiles(srcRoot)
      .map((path) => relative(srcRoot, path).replace(/\\/g, "/"))
      .filter((rel) => rel !== "gallery/cache/fullPhotoStore.ts" && rel !== "db/index.ts")
      .filter((rel) => /fullPhotos\??\.(put|add|bulkPut|bulkAdd|get)\(/.test(read(rel)));
    // gifLoader reads by blob id for the grid's full-GIF swap; it never writes.
    expect(offenders).toEqual(["utils/gifLoader.ts"]);
  });

  it("the Viewer passes its secure flag to the loader, the preloader and its slideshow", () => {
    const src = read("pages/Viewer.tsx");
    expect(src).toMatch(/usePhotoPreload\(\s*photoIds, currentIndex, secureMediaTypeOf, secureGallery,?\s*\)/);
    expect(src).toContain("useViewerMedia(preloadCache, secureGallery)");
    expect(src).toContain("<SlideshowHost slideshow={slideshow} persist={!secureGallery} />");
  });

  it("securing photos forgets their cached full-size copies", () => {
    expect(read("utils/secureAdd.ts")).toContain("await forgetFullPhotos(");
  });

  it("the sync hook purges cache entries that are no longer library photos", () => {
    expect(read("gallery/hooks/usePhotoSync.ts")).toContain("purgeUnownedFullPhotos()");
  });
});
