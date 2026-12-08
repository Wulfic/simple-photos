//! Dog / cat detection with YOLOX-s (O3).
//!
//! The model is the official Megvii `yolox_s.onnx` export (Apache-2.0):
//! input `images` `[1, 3, 640, 640]`, **BGR, raw 0–255, no normalisation**,
//! letterboxed into the top-left corner with pad value 114; output `[1, 8400,
//! 85]` = per anchor `(dx, dy, log w, log h, objectness, 80 COCO class
//! scores)`, objectness and class scores already sigmoided, box NOT decoded.
//! Anchors are the cells of the stride-8, -16 and -32 grids in that order.
//!
//! Everything except [`run`] is pure so the maths is unit-tested without the
//! model file.

use image::{imageops::FilterType, DynamicImage, GenericImageView};
use ort::session::Session;

use crate::ai::models::BoundingBox;

/// Network input edge in pixels.
pub const INPUT: usize = 640;
const STRIDES: [usize; 3] = [8, 16, 32];
const PAD_VALUE: f32 = 114.0;
/// Values per anchor row: 4 box + 1 objectness + 80 classes.
const ROW: usize = 85;
/// COCO class indices YOLOX was trained on. Pets are dogs and cats only
/// (owner decision 2026-12-08); other animals keep their MobileNet tags.
const COCO_CAT: usize = 15;
const COCO_DOG: usize = 16;

/// Minimum `objectness × class` score for a pet box.
pub const MIN_SCORE: f32 = 0.45;
/// Boxes overlapping a stronger box by more than this IoU are dropped —
/// class-agnostic, so one animal scored as both cat and dog yields one box.
pub const NMS_IOU: f32 = 0.45;
/// At most this many pets per photo (crowded dog-park shots).
pub const MAX_PER_PHOTO: usize = 10;
/// Boxes whose long edge is shorter than this (source pixels) are too small
/// to identify an individual animal and are not stored.
pub const MIN_LONG_EDGE_PX: f32 = 32.0;

/// One detected animal in source-image pixels.
#[derive(Debug, Clone, PartialEq)]
pub struct PetBox {
    pub species: &'static str,
    pub score: f32,
    /// Top-left x, y and width, height in source pixels.
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
}

impl PetBox {
    /// The box normalised to `0..1` of the source image, clamped inside it.
    pub fn normalised(&self, img_w: u32, img_h: u32) -> BoundingBox {
        let (iw, ih) = (img_w.max(1) as f32, img_h.max(1) as f32);
        let x0 = (self.x / iw).clamp(0.0, 1.0);
        let y0 = (self.y / ih).clamp(0.0, 1.0);
        let x1 = ((self.x + self.w) / iw).clamp(0.0, 1.0);
        let y1 = ((self.y + self.h) / ih).clamp(0.0, 1.0);
        BoundingBox {
            x: x0,
            y: y0,
            w: x1 - x0,
            h: y1 - y0,
        }
    }
}

/// Scale factor from source pixels to network pixels (`min(640/w, 640/h)`).
pub fn letterbox_ratio(img_w: u32, img_h: u32) -> f32 {
    (INPUT as f32 / img_w.max(1) as f32).min(INPUT as f32 / img_h.max(1) as f32)
}

/// Build the `[1, 3, 640, 640]` BGR input tensor and return it with the ratio
/// used, so detections can be mapped back with [`decode`].
pub fn preprocess(img: &DynamicImage) -> (ndarray::Array4<f32>, f32) {
    let (w, h) = img.dimensions();
    let r = letterbox_ratio(w, h);
    let nw = ((w as f32 * r).round() as u32).clamp(1, INPUT as u32);
    let nh = ((h as f32 * r).round() as u32).clamp(1, INPUT as u32);
    let rgb = img.resize_exact(nw, nh, FilterType::Triangle).to_rgb8();

    let mut input = ndarray::Array4::<f32>::from_elem((1, 3, INPUT, INPUT), PAD_VALUE);
    for (x, y, p) in rgb.enumerate_pixels() {
        let (x, y) = (x as usize, y as usize);
        // BGR channel order.
        input[[0, 0, y, x]] = p[2] as f32;
        input[[0, 1, y, x]] = p[1] as f32;
        input[[0, 2, y, x]] = p[0] as f32;
    }
    (input, r)
}

/// Number of anchor rows the 640 input produces (6400 + 1600 + 400).
pub fn anchor_count() -> usize {
    STRIDES.iter().map(|s| (INPUT / s) * (INPUT / s)).sum()
}

/// Decode raw YOLOX output rows into pet boxes in source pixels, then apply
/// the score floor, the minimum size, class-agnostic NMS and the per-photo cap.
///
/// `ratio` is the value [`preprocess`] returned; `img_w`/`img_h` bound the
/// boxes. Malformed output (wrong length) yields no boxes rather than a panic.
pub fn decode(out: &[f32], ratio: f32, img_w: u32, img_h: u32) -> Vec<PetBox> {
    let n = anchor_count();
    if out.len() != n * ROW || ratio <= 0.0 {
        tracing::warn!(
            got = out.len(),
            expected = n * ROW,
            "pet detector: unexpected YOLOX output size — no pets decoded"
        );
        return Vec::new();
    }
    let (iw, ih) = (img_w as f32, img_h as f32);
    let mut boxes = Vec::new();
    let mut row = 0usize;
    for &stride in &STRIDES {
        let cells = INPUT / stride;
        for gy in 0..cells {
            for gx in 0..cells {
                let r = &out[row * ROW..(row + 1) * ROW];
                row += 1;
                let obj = r[4];
                let (cat, dog) = (obj * r[5 + COCO_CAT], obj * r[5 + COCO_DOG]);
                let (species, score) = if dog >= cat {
                    ("dog", dog)
                } else {
                    ("cat", cat)
                };
                if score.is_nan() || score < MIN_SCORE {
                    continue;
                }
                let s = stride as f32;
                let cx = (r[0] + gx as f32) * s / ratio;
                let cy = (r[1] + gy as f32) * s / ratio;
                let w = r[2].exp() * s / ratio;
                let h = r[3].exp() * s / ratio;
                if !(cx.is_finite() && cy.is_finite() && w.is_finite() && h.is_finite()) {
                    continue;
                }
                let x0 = (cx - w / 2.0).clamp(0.0, iw);
                let y0 = (cy - h / 2.0).clamp(0.0, ih);
                let x1 = (cx + w / 2.0).clamp(0.0, iw);
                let y1 = (cy + h / 2.0).clamp(0.0, ih);
                let (bw, bh) = (x1 - x0, y1 - y0);
                if bw.max(bh) < MIN_LONG_EDGE_PX || bw <= 0.0 || bh <= 0.0 {
                    continue;
                }
                boxes.push(PetBox {
                    species,
                    score,
                    x: x0,
                    y: y0,
                    w: bw,
                    h: bh,
                });
            }
        }
    }
    nms(boxes)
}

fn iou(a: &PetBox, b: &PetBox) -> f32 {
    let ix = ((a.x + a.w).min(b.x + b.w) - a.x.max(b.x)).max(0.0);
    let iy = ((a.y + a.h).min(b.y + b.h) - a.y.max(b.y)).max(0.0);
    let inter = ix * iy;
    let union = a.w * a.h + b.w * b.h - inter;
    if union <= 0.0 {
        0.0
    } else {
        inter / union
    }
}

/// Greedy class-agnostic NMS, strongest first, capped at [`MAX_PER_PHOTO`].
pub fn nms(mut boxes: Vec<PetBox>) -> Vec<PetBox> {
    boxes.sort_by(|a, b| b.score.total_cmp(&a.score));
    let mut keep: Vec<PetBox> = Vec::new();
    for b in boxes {
        if keep.len() >= MAX_PER_PHOTO {
            break;
        }
        if keep.iter().all(|k| iou(k, &b) <= NMS_IOU) {
            keep.push(b);
        }
    }
    keep
}

/// Run the detector on `img`.
pub fn run(img: &DynamicImage, session: &mut Session) -> anyhow::Result<Vec<PetBox>> {
    let (w, h) = img.dimensions();
    let (input, ratio) = preprocess(img);
    let tensor =
        ort::value::Tensor::from_array(input).map_err(|e| anyhow::anyhow!("yolox tensor: {e}"))?;
    let outputs = session
        .run(ort::inputs![tensor])
        .map_err(|e| anyhow::anyhow!("yolox run: {e}"))?;
    let (_shape, data) = outputs[0]
        .try_extract_tensor::<f32>()
        .map_err(|e| anyhow::anyhow!("yolox output: {e}"))?;
    Ok(decode(data, ratio, w, h))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// An all-zero output except the given anchor rows.
    fn output_with(rows: &[(usize, [f32; 4], f32, usize, f32)]) -> Vec<f32> {
        let mut out = vec![0.0f32; anchor_count() * ROW];
        for &(row, b, obj, class, score) in rows {
            let r = &mut out[row * ROW..(row + 1) * ROW];
            r[..4].copy_from_slice(&b);
            r[4] = obj;
            r[5 + class] = score;
        }
        out
    }

    /// Row index of grid cell (gx, gy) on the stride-`s` grid.
    fn row_of(stride: usize, gx: usize, gy: usize) -> usize {
        let mut base = 0;
        for &s in &STRIDES {
            if s == stride {
                return base + gy * (INPUT / s) + gx;
            }
            base += (INPUT / s) * (INPUT / s);
        }
        unreachable!()
    }

    #[test]
    fn anchor_count_matches_the_model_output() {
        assert_eq!(anchor_count(), 8400);
    }

    #[test]
    fn decodes_a_dog_back_into_source_pixels() {
        // Stride 32, cell (10, 5): centre = (10.5·32, 5.5·32) = (336, 176)
        // network px; w = h = e^ln(4)·32 = 128 network px. Source is 1280×960
        // ⇒ ratio 0.5 ⇒ centre (672, 352), size 256.
        let row = row_of(32, 10, 5);
        let out = output_with(&[(row, [0.5, 0.5, 4f32.ln(), 4f32.ln()], 0.9, COCO_DOG, 0.9)]);
        let r = letterbox_ratio(1280, 960);
        assert_eq!(r, 0.5);
        let got = decode(&out, r, 1280, 960);
        assert_eq!(got.len(), 1);
        let d = &got[0];
        assert_eq!(d.species, "dog");
        assert!((d.score - 0.81).abs() < 1e-5);
        assert!(
            (d.x - 544.0).abs() < 0.01 && (d.y - 224.0).abs() < 0.01,
            "{d:?}"
        );
        assert!(
            (d.w - 256.0).abs() < 0.01 && (d.h - 256.0).abs() < 0.01,
            "{d:?}"
        );
        let n = d.normalised(1280, 960);
        assert!((n.x - 0.425).abs() < 1e-5 && (n.w - 0.2).abs() < 1e-5);
    }

    #[test]
    fn non_pet_classes_and_weak_scores_are_ignored() {
        let person = 0;
        let out = output_with(&[
            (row_of(32, 1, 1), [0.5, 0.5, 1.0, 1.0], 0.99, person, 0.99),
            // 0.6 × 0.7 = 0.42 < MIN_SCORE
            (row_of(32, 5, 5), [0.5, 0.5, 1.0, 1.0], 0.6, COCO_CAT, 0.7),
        ]);
        assert!(decode(&out, 1.0, 640, 640).is_empty());
    }

    #[test]
    fn an_animal_scored_as_cat_and_dog_is_one_box_and_two_animals_are_two() {
        let same = [0.5, 0.5, 3f32.ln(), 3f32.ln()];
        let out = output_with(&[
            (row_of(32, 4, 4), same, 0.9, COCO_DOG, 0.8),
            // Neighbouring cell, nearly the same box, scored as a cat.
            (
                row_of(32, 4, 4) + 1,
                [-0.4, 0.5, 3f32.ln(), 3f32.ln()],
                0.9,
                COCO_CAT,
                0.6,
            ),
            // Far away: a second animal.
            (row_of(32, 15, 15), same, 0.9, COCO_CAT, 0.9),
        ]);
        let got = decode(&out, 1.0, 640, 640);
        assert_eq!(got.len(), 2, "{got:?}");
        assert_eq!(got[0].species, "cat");
        assert_eq!(got[1].species, "dog");
    }

    #[test]
    fn tiny_boxes_are_dropped_and_the_count_is_capped() {
        // w = h = e^0·8 = 8 px < MIN_LONG_EDGE_PX.
        let tiny = output_with(&[(row_of(8, 3, 3), [0.5, 0.5, 0.0, 0.0], 0.9, COCO_DOG, 0.9)]);
        assert!(decode(&tiny, 1.0, 640, 640).is_empty());

        let rows: Vec<_> = (0..(MAX_PER_PHOTO + 5))
            .map(|i| {
                (
                    row_of(32, i % 20, (i / 20) * 3),
                    [0.5, 0.5, 0.0, 0.0],
                    0.9,
                    COCO_CAT,
                    0.9,
                )
            })
            .collect();
        assert_eq!(
            decode(&output_with(&rows), 1.0, 640, 640).len(),
            MAX_PER_PHOTO
        );
    }

    #[test]
    fn malformed_output_decodes_to_nothing() {
        assert!(decode(&[0.0; 85], 1.0, 640, 640).is_empty());
        assert!(decode(&vec![0.0; anchor_count() * ROW], 0.0, 640, 640).is_empty());
    }

    #[test]
    fn preprocess_letterboxes_top_left_in_bgr() {
        // 64×32 pure red ⇒ ratio 10 ⇒ 640×320 content, rest padded.
        let img =
            DynamicImage::ImageRgb8(image::RgbImage::from_pixel(64, 32, image::Rgb([255, 0, 0])));
        let (t, r) = preprocess(&img);
        assert_eq!(r, 10.0);
        assert_eq!(t[[0, 0, 10, 10]], 0.0); // B
        assert_eq!(t[[0, 2, 10, 10]], 255.0); // R
        assert_eq!(t[[0, 2, 400, 10]], PAD_VALUE);
    }
}
