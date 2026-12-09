import { describe, expect, it } from "vitest";
import {
  addedByLabel,
  myMemberUserId,
  neighbourRef,
  sharedContentSize,
  sharedMediaUrl,
  sharedSlides,
  viewKind,
} from "./sharedViewer";
import { getEffectiveAspectRatio } from "../utils/thumbnailCss";

describe("sharedMediaUrl (Q12b)", () => {
  it("builds the server media route with the access token as ?token=", () => {
    expect(sharedMediaUrl("p 1", "thumb", "a.b/c")).toBe("/api/photos/p%201/thumb?token=a.b%2Fc");
    expect(sharedMediaUrl("p1", "file", null)).toBe("/api/photos/p1/file");
  });
});

describe("viewKind", () => {
  it("plays videos and audio, shows everything else as an image (GIFs animate in <img>)", () => {
    expect(viewKind({ media_type: "video", mime_type: "video/mp4" })).toBe("video");
    expect(viewKind({ media_type: "photo", mime_type: "video/quicktime" })).toBe("video");
    expect(viewKind({ media_type: "audio", mime_type: "audio/mpeg" })).toBe("audio");
    expect(viewKind({ media_type: "gif", mime_type: "image/gif" })).toBe("image");
    expect(viewKind({ media_type: "photo", mime_type: "image/jpeg" })).toBe("image");
  });
});

describe("neighbourRef", () => {
  const items = [{ photo_ref: "a" }, { photo_ref: "b" }, { photo_ref: "c" }];
  it("steps within the album and stops at both ends", () => {
    expect(neighbourRef(items, "b", 1)).toBe("c");
    expect(neighbourRef(items, "b", -1)).toBe("a");
    expect(neighbourRef(items, "a", -1)).toBeNull();
    expect(neighbourRef(items, "c", 1)).toBeNull();
    expect(neighbourRef(items, "gone", 1)).toBeNull();
  });
});

describe("sharedContentSize", () => {
  it("frames the viewer at the same crop-effective aspect the grid tile uses", () => {
    const crop = JSON.stringify({ x: 0, y: 0, width: 0.5, height: 1, rotate: 90 });
    const size = sharedContentSize({ width: 4000, height: 3000, crop_metadata: crop });
    expect(size).not.toBeNull();
    expect(size!.w / size!.h).toBeCloseTo(getEffectiveAspectRatio(4000, 3000, crop));
    expect(sharedContentSize({ width: 0, height: 3000, crop_metadata: null })).toBeNull();
  });
});

describe("sharedSlides / addedByLabel", () => {
  it("feeds the slideshow photo refs with their media type", () => {
    expect(sharedSlides([{ photo_ref: "a", media_type: "video" }])).toEqual([{ blobId: "a", mediaType: "video" }]);
  });

  it("says 'you' for the caller's own contributions", () => {
    expect(addedByLabel({ added_by_username: "sam" }, "sam")).toBe("Added by you");
    expect(addedByLabel({ added_by_username: "sam" }, "kim")).toBe("Added by sam");
    expect(addedByLabel({ added_by_username: null }, "sam")).toBeNull();
  });

  it("finds the caller's member id for Leave, or null when not a member", () => {
    const members = [{ user_id: "u1", username: "sam" }, { user_id: "u2", username: "kim" }];
    expect(myMemberUserId(members, "kim")).toBe("u2");
    expect(myMemberUserId(members, "owner")).toBeNull();
    expect(myMemberUserId(members, null)).toBeNull();
  });
});
