package com.simplephotos.ui.screens.library

/**
 * Face-tile framing maths — the Kotlin twin of `web/src/utils/thumbnailCss.ts`
 * (`faceCropRect`). Kept Android-free so it is JVM-unit-testable: this is pure
 * arithmetic and must not need a device to verify, which is precisely what
 * #48 got wrong on both platforms at once.
 *
 * Both platforms previously scaled the thumbnail about a transform-origin set
 * to the face centre. Scaling about a point holds that point STILL — it does
 * not move it to the middle — so every face rendered wherever it already was,
 * up and to the left for the common case. Android was worse than web because
 * `ContentScale.Crop` centre-cropped the aspect-preserving thumbnail to a
 * square first, so the bbox (normalised against the whole photo) was being
 * applied in a coordinate space it did not belong to.
 *
 * The fix is to stop asking "where does the face land after a crop?" and
 * instead place the window ourselves.
 */

/** Face bounding box, normalised 0–1 against the whole photo. */
data class TileFaceBox(val x: Float, val y: Float, val w: Float, val h: Float)

/**
 * Build a [TileFaceBox] from a cluster DTO's four independently-nullable
 * `rep_bbox_*` doubles, or null when the server resolved no box.
 *
 * Width and height are the load-bearing pair — a box with no extent cannot be
 * framed — while a missing origin is a legitimate zero. That asymmetry is the
 * whole reason this is a function: it is the Kotlin twin of web's
 * `clusterFaceCropStyle`, whose doc records that inlining the guard per call
 * site is exactly how the Albums-page row ended up with no framing at all
 * (#48d). Two cluster screens need it here — People and Pets — so it is written
 * once and called twice.
 */
fun tileFaceBoxOf(x: Double?, y: Double?, w: Double?, h: Double?): TileFaceBox? =
    if (w != null && h != null) {
        TileFaceBox((x ?: 0.0).toFloat(), (y ?: 0.0).toFloat(), w.toFloat(), h.toFloat())
    } else {
        null
    }

/** Fraction of the tile the face should roughly occupy after zooming. */
const val FACE_TARGET_FRACTION = 0.6f

/** Upper bound on the magnification so a tiny far-away face doesn't pixel-explode. */
const val FACE_MAX_ZOOM = 3f

/**
 * The sub-rectangle of the source image to draw.
 *  - [zx]/[zy] — visible fraction of the image per axis (1 = all of it).
 *  - [px]/[py] — where to pin that window, on the CSS `background-position`
 *    scale (0 = flush left/top, 1 = flush right/bottom). Shared with web so the
 *    two platforms cannot disagree about what the numbers mean.
 */
data class FaceCropRect(val zx: Float, val zy: Float, val px: Float, val py: Float)

/**
 * Position value that centres image-point [c] when [z] of the axis is visible.
 *
 * With container C and image I, the offset is p·(C − I), so image-point c lands
 * at p·(C − I) + c·I. Setting that to the centre C/2 and substituting z = C/I
 * gives p = (c − z/2)/(1 − z).
 *
 * At z = 1 the whole axis shows, so there is no pan freedom and no solution —
 * every p draws identically. Return the midpoint instead of dividing by zero.
 */
internal fun facePosition(c: Float, z: Float): Float =
    if (z >= 1f) 0.5f else ((c - z / 2f) / (1f - z)).coerceIn(0f, 1f)

/**
 * Map a normalised face box to the image window that frames it inside a
 * **square** tile. Twin of web's `faceCropRect` in `thumbnailCss.ts`.
 *
 * The box is normalised against the whole photo, and every thumbnail (server,
 * Android, web) is an aspect-preserving, EXIF-oriented downscale, so the
 * fractions carry over to the drawn image unchanged.
 *
 * [imageAspect] is the drawn image's intrinsic width / height. It is required:
 * a square tile shows a pixel-SQUARE window undistorted and nothing else, and a
 * normalised box says nothing about pixels. #48's version scaled the box by one
 * factor per axis and called that square — true only for a box that is square
 * in pixels. O4 measured live face boxes at 0.77 w/h on average (85 % narrower
 * than 0.85), so every People tile drew stretched ~1.3× wide. The tile reads
 * the aspect off the loaded image, the only source guaranteed to match it.
 *
 * Window side (in units of the image height) = the face's longer pixel side
 * divided by [targetFraction], clamped to [short side × [minVisibleFraction],
 * short side]: never larger than the photo, never magnifying a plain cover crop
 * more than 1 / [minVisibleFraction]. Centred on the face; slid back inside the
 * image where the face sits near an edge ([facePosition] clamps).
 *
 * Returns null for a missing or degenerate box or aspect; the caller draws a
 * plain crop.
 */
fun faceCropRect(
    box: TileFaceBox?,
    imageAspect: Float,
    targetFraction: Float = FACE_TARGET_FRACTION,
    minVisibleFraction: Float = 1f / FACE_MAX_ZOOM,
): FaceCropRect? {
    if (box == null) return null
    if (!box.x.isFinite() || !box.y.isFinite() || !box.w.isFinite() || !box.h.isFinite()) return null
    if (box.w <= 0f || box.h <= 0f) return null
    if (!imageAspect.isFinite() || imageAspect <= 0f) return null

    // A bbox larger than the photo is server garbage; clamp before it poisons
    // the ratios below.
    val bw = minOf(1f, box.w)
    val bh = minOf(1f, box.h)

    // Pixel geometry in units of the image height: the image is A × 1.
    val a = imageAspect
    val shortSide = minOf(a, 1f)
    val faceSide = maxOf(bw * a, bh)
    val side = minOf(
        shortSide,
        maxOf(shortSide * minVisibleFraction, faceSide / maxOf(targetFraction, 0.0001f)),
    )

    val zx = side / a
    val zy = side
    val cx = (box.x + bw / 2f).coerceIn(0f, 1f)
    val cy = (box.y + bh / 2f).coerceIn(0f, 1f)

    return FaceCropRect(zx = zx, zy = zy, px = facePosition(cx, zx), py = facePosition(cy, zy))
}

/**
 * Width / height from an image's intrinsic size, or null while it has none
 * (Compose reports an unknown size as NaN, a vector as its viewport).
 */
fun intrinsicAspect(width: Float, height: Float): Float? =
    if (width.isFinite() && height.isFinite() && width > 0f && height > 0f) width / height else null

/** What a face tile draws — the twin of web's `faceFramedImgStyle`. */
sealed interface TileFraming {
    /** No box: the whole photo, centre-cropped. */
    object Plain : TileFraming

    /** Box known, image size not yet: draw nothing rather than a crop that jumps. */
    object Waiting : TileFraming

    data class Framed(val rect: FaceCropRect) : TileFraming
}

/** Pure, so the tile's one decision is JVM-testable. A degenerate box ⇒ [TileFraming.Plain]. */
fun tileFraming(box: TileFaceBox?, imageAspect: Float?): TileFraming = when {
    box == null -> TileFraming.Plain
    imageAspect == null -> TileFraming.Waiting
    else -> faceCropRect(box, imageAspect)?.let { TileFraming.Framed(it) } ?: TileFraming.Plain
}
