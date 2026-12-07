import { describe, it, expect, vi } from "vitest";
import {
  blobStreamUrl,
  streamBlobIdOf,
  planViewerLoad,
  shouldRetryStream,
  refreshedStreamUrl,
  mayPreloadWhole,
  resolveViewerHint,
} from "./mediaStream";

const BLOB = "0b6c1f0e-6a0e-4c4e-9a43-1c2d3e4f5a6b";
const tokens = { accessToken: "jwt.a.b", galleryToken: null };

describe("blobStreamUrl", () => {
  it("carries the access token in the query", () => {
    expect(blobStreamUrl(BLOB, tokens)).toBe(`/api/blobs/${BLOB}/stream?token=jwt.a.b`);
  });

  it("adds the unlock token for the Secure Gallery", () => {
    const url = blobStreamUrl(BLOB, { accessToken: "t", galleryToken: "sec_1_ab" });
    expect(url).toBe(`/api/blobs/${BLOB}/stream?token=t&gallery_token=sec_1_ab`);
  });

  it("is null without an access token (the route would only 401)", () => {
    expect(blobStreamUrl(BLOB, { accessToken: null, galleryToken: "sec_1_ab" })).toBeNull();
  });

  it("round-trips through streamBlobIdOf, absolute or relative", () => {
    const url = blobStreamUrl(BLOB, tokens)!;
    expect(streamBlobIdOf(url)).toBe(BLOB);
    expect(streamBlobIdOf(`http://box:8080${url}`)).toBe(BLOB);
  });

  it("does not mistake other URLs for a stream", () => {
    expect(streamBlobIdOf(`blob:http://box/${BLOB}`)).toBeNull();
    expect(streamBlobIdOf(`/api/blobs/${BLOB}`)).toBeNull();
    expect(streamBlobIdOf(`/api/blobs/${BLOB}/thumb`)).toBeNull();
    expect(streamBlobIdOf(null)).toBeNull();
  });
});

describe("planViewerLoad", () => {
  it("streams a video the row says is a video", () => {
    const plan = planViewerLoad(BLOB, { mediaType: "video", mimeType: "video/quicktime", filename: "a.mov" }, tokens);
    expect(plan).toEqual({
      kind: "stream",
      url: `/api/blobs/${BLOB}/stream?token=jwt.a.b`,
      mediaType: "video",
      mimeType: "video/quicktime",
      filename: "a.mov",
    });
  });

  it("streams audio", () => {
    expect(planViewerLoad(BLOB, { mediaType: "audio" }, tokens).kind).toBe("stream");
  });

  it("streams a secure video, which has a type and name but no MIME", () => {
    const plan = planViewerLoad(BLOB, { mediaType: "video", filename: "s.mp4" }, { accessToken: "t", galleryToken: "sec_1_ab" });
    expect(plan.kind).toBe("stream");
    if (plan.kind !== "stream") return;
    expect(plan.url).toContain("gallery_token=sec_1_ab");
    expect(plan.mimeType).toBe("video/mp4");
    expect(plan.filename).toBe("s.mp4");
  });

  it("downloads photos and GIFs whole", () => {
    expect(planViewerLoad(BLOB, { mediaType: "photo" }, tokens)).toEqual({ kind: "download", reason: "not-streamable" });
    expect(planViewerLoad(BLOB, { mediaType: "gif" }, tokens).kind).toBe("download");
  });

  it("downloads when the type is unknown — only the decrypted payload can tell", () => {
    expect(planViewerLoad(BLOB, undefined, tokens)).toEqual({ kind: "download", reason: "not-streamable" });
  });

  it("downloads when there is no token to put in the URL", () => {
    expect(planViewerLoad(BLOB, { mediaType: "video" }, { accessToken: null, galleryToken: null }))
      .toEqual({ kind: "download", reason: "no-token" });
  });
});

describe("shouldRetryStream", () => {
  const src = `/api/blobs/${BLOB}/stream?token=old`;

  it("retries a network error (mid-play 401) once", () => {
    expect(shouldRetryStream(src, 2, null)).toBe(true);
    expect(shouldRetryStream(src, 2, BLOB)).toBe(false);
  });

  it("retries SRC_NOT_SUPPORTED, which is how a 401 on the first request surfaces", () => {
    expect(shouldRetryStream(src, 4, null)).toBe(true);
  });

  it("never retries a decode error or an aborted load", () => {
    expect(shouldRetryStream(src, 3, null)).toBe(false);
    expect(shouldRetryStream(src, 1, null)).toBe(false);
    expect(shouldRetryStream(src, null, null)).toBe(false);
  });

  it("never retries an object URL — nothing to refresh", () => {
    expect(shouldRetryStream(`blob:http://box/${BLOB}`, 2, null)).toBe(false);
  });

  it("a retry spent on one blob does not block another", () => {
    expect(shouldRetryStream(src, 2, "some-other-blob")).toBe(true);
  });
});

describe("refreshedStreamUrl", () => {
  const src = `/api/blobs/${BLOB}/stream?token=old&gallery_token=sec_1_old`;

  it("rebuilds the URL with the refreshed tokens", async () => {
    const refresh = vi.fn().mockResolvedValue(true);
    const url = await refreshedStreamUrl(src, refresh, () => ({ accessToken: "new", galleryToken: "sec_2_new" }));
    expect(refresh).toHaveBeenCalledOnce();
    expect(url).toBe(`/api/blobs/${BLOB}/stream?token=new&gallery_token=sec_2_new`);
  });

  it("is null when the refresh fails", async () => {
    const url = await refreshedStreamUrl(src, vi.fn().mockResolvedValue(false), () => ({ accessToken: "x", galleryToken: null }));
    expect(url).toBeNull();
  });

  it("does not refresh for a URL that is not a stream", async () => {
    const refresh = vi.fn().mockResolvedValue(true);
    expect(await refreshedStreamUrl("blob:http://box/x", refresh)).toBeNull();
    expect(refresh).not.toHaveBeenCalled();
  });
});

describe("mayPreloadWhole", () => {
  it("preloads photos", () => {
    expect(mayPreloadWhole("photo", undefined)).toBe(true);
    expect(mayPreloadWhole(undefined, "photo")).toBe(true);
    expect(mayPreloadWhole(undefined, undefined)).toBe(true);
  });

  it("never preloads a regular video or audio", () => {
    expect(mayPreloadWhole("video", undefined)).toBe(false);
    expect(mayPreloadWhole("audio", undefined)).toBe(false);
  });

  it("never preloads a SECURE video, which db.photos never holds", () => {
    expect(mayPreloadWhole(undefined, "video")).toBe(false);
  });
});

describe("resolveViewerHint", () => {
  it("prefers the db.photos row", () => {
    const hint = resolveViewerHint(
      { mediaType: "video", mimeType: "video/mp4", filename: "a.mp4" },
      { media_type: "photo", filename: "other" },
    );
    expect(hint).toEqual({ mediaType: "video", mimeType: "video/mp4", filename: "a.mp4" });
  });

  it("falls back to the secure item, which db.photos never holds — so it can stream", () => {
    const hint = resolveViewerHint(undefined, { media_type: "video", filename: "s.mp4" });
    expect(hint).toEqual({ mediaType: "video", filename: "s.mp4" });
    expect(planViewerLoad(BLOB, hint, tokens).kind).toBe("stream");
  });

  it("is undefined with neither — the viewer downloads", () => {
    expect(resolveViewerHint(undefined, undefined)).toBeUndefined();
  });
});
