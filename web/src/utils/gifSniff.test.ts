import { describe, it, expect } from "vitest";
import { isAnimatedGif, isGif } from "./gifSniff";

const ascii = (s: string) => Array.from(s, (c) => c.charCodeAt(0));

/** A GIF89a prefix: header, logical screen descriptor, 2-colour global table. */
function gifPrefix(): number[] {
  return [...ascii("GIF89a"), 1, 0, 1, 0, 0x80, 0, 0, 0, 0, 0, 255, 255, 255];
}

/** The NETSCAPE looping application extension, as ffmpeg `-loop 0` writes it. */
function loopExtension(id = "NETSCAPE2.0"): number[] {
  return [0x21, 0xff, 0x0b, ...ascii(id), 0x03, 0x01, 0x00, 0x00, 0x00];
}

const bytes = (...parts: number[][]) => new Uint8Array(parts.flat());

describe("gifSniff", () => {
  it("an ffmpeg-made looping GIF is animated", () => {
    expect(isAnimatedGif(bytes(gifPrefix(), loopExtension(), [0x2c]))).toBe(true);
  });

  it("the ANIMEXTS alias counts too", () => {
    expect(isAnimatedGif(bytes(gifPrefix(), loopExtension("ANIMEXTS1.0")))).toBe(true);
  });

  it("a single-frame GIF (the static fallback) is a GIF but not animated", () => {
    const still = bytes(gifPrefix(), [0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0], [0x3b]);
    expect(isGif(still)).toBe(true);
    expect(isAnimatedGif(still)).toBe(false);
  });

  it("a JPEG thumbnail is neither — the phone's GIF thumbs are JPEGs", () => {
    const jpeg = bytes([0xff, 0xd8, 0xff, 0xe0], ascii("NETSCAPE2.0"));
    expect(isGif(jpeg)).toBe(false);
    expect(isAnimatedGif(jpeg)).toBe(false);
  });

  it("accepts an ArrayBuffer and tolerates truncated input", () => {
    expect(isAnimatedGif(bytes(gifPrefix(), loopExtension()).buffer)).toBe(true);
    expect(isAnimatedGif(new Uint8Array([0x47, 0x49]))).toBe(false);
    expect(isAnimatedGif(new Uint8Array())).toBe(false);
  });
});
