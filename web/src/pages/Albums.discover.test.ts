import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

/**
 * N7: People / Pets / Memories / Trips vanished while the server was busy
 * because each loader swallowed its error in an empty catch and never tried
 * again. The page can't be rendered here (no jsdom), so this guards the source:
 * every discover loader goes through loadWithRetry, and the silent catches are gone.
 */
const src = readFileSync(join(dirname(fileURLToPath(import.meta.url)), "Albums.tsx"), "utf8");

describe("Albums discover sections (N7)", () => {
  it("no loader swallows its error silently", () => {
    expect(src).not.toMatch(/catch\s*\{\s*\/\*[^*]*may not be enabled[^*]*\*\/\s*\}/);
  });

  it.each([
    ["listFaceClusters", "people"],
    ["listPetClusters", "pets"],
    ["listMemories", "memories"],
    ["listTrips", "trips"],
  ])("%s is loaded with retry and reported as the %s section", (call, section) => {
    expect(src).toContain(`loadDiscoverSection("${section}", () => api.`);
    expect(src).toMatch(new RegExp(`loadDiscoverSection\\("${section}", \\(\\) => api\\.\\w+\\.${call}\\(\\)`));
  });

  it("the shared loader reports through the diagnostic logger and keeps the last data", () => {
    expect(src).toContain("loadWithRetry(");
    expect(src).toContain("diagnosticLogger.warn(");
  });
});
