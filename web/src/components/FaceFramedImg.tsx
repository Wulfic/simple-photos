import { useLayoutEffect, useRef, useState } from "react";
import { faceFramedImgStyle, type FaceBox, type FaceCropOptions } from "../utils/thumbnailCss";
import { diagnosticLogger } from "../utils/diagnosticLogger";

/** Natural width / height of a decoded image, or null before it has a size. */
function naturalAspect(img: HTMLImageElement): number | null {
  return img.naturalWidth > 0 && img.naturalHeight > 0 ? img.naturalWidth / img.naturalHeight : null;
}

/**
 * An <img> framed onto a detected face (or pet) inside a SQUARE, `relative`,
 * clipping container. With no box it is a plain `object-cover` image.
 *
 * The framing needs the drawn image's aspect ratio (see `faceCropRect`), which
 * only the loaded image knows — so a framed image stays invisible until its
 * natural size is read, instead of flashing a cover crop and then jumping.
 * The aspect is stored with the `src` it was read from, so a recycled tile never
 * frames a new image with the previous one's shape.
 *
 * Do not round the image itself: the container clips, and rounding the blown-up
 * image can cut a corner-anchored crop back off the tile.
 */
export function FaceFramedImg({
  src,
  alt,
  box,
  options,
  className = "w-full h-full object-cover",
}: {
  src: string;
  alt: string;
  box: FaceBox | null;
  options?: FaceCropOptions;
  className?: string;
}) {
  const ref = useRef<HTMLImageElement>(null);
  const [loaded, setLoaded] = useState<{ src: string; aspect: number } | null>(null);

  // A cached image can finish before React attaches onLoad.
  useLayoutEffect(() => {
    const aspect = ref.current?.complete ? naturalAspect(ref.current) : null;
    if (aspect != null) setLoaded({ src, aspect });
  }, [src]);

  const aspect = loaded?.src === src ? loaded.aspect : null;
  const style = faceFramedImgStyle(box, aspect, options);

  return (
    <img
      ref={ref}
      src={src}
      alt={alt}
      style={style}
      className={className}
      onLoad={(e) => {
        const a = naturalAspect(e.currentTarget);
        if (a != null) setLoaded({ src, aspect: a });
      }}
      onError={() => diagnosticLogger.warn("FaceFramedImg", "thumbnail failed to load", { alt })}
    />
  );
}
