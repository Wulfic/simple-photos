//! Per-animal embedding with DINOv2-small (O3).
//!
//! The model is the `onnx-community/dinov2-small` export (Apache-2.0): input
//! `pixel_values` `[1, 3, H, W]` RGB with ImageNet mean/std, output
//! `last_hidden_state` `[1, 1 + patches, 384]`; row 0 is the (layer-normed)
//! CLS token, which is the embedding. DINOv2's self-supervised features keep
//! instance detail (coat pattern, markings, face shape) that a classifier head
//! throws away — the reason the old MobileNet logits could not tell one dog
//! from another, or even a dog from a cat (0.56).

use image::{imageops::FilterType, DynamicImage, GenericImageView, Rgb, RgbImage};
use ort::session::Session;

use crate::ai::models::BoundingBox;

/// Network input edge in pixels (16 × 16 patches of 14 px).
pub const INPUT: u32 = 224;
/// Embedding width (CLS token of ViT-S).
pub const DIM: usize = 384;
/// Context kept around the detector box on each side, as a fraction of it.
pub const PAD: f32 = 0.10;
const MEAN: [f32; 3] = [0.485, 0.456, 0.406];
const STD: [f32; 3] = [0.229, 0.224, 0.225];

/// The pixel rectangle `(x, y, w, h)` to embed: the normalised `bbox` grown by
/// [`PAD`] per side and clamped to the image. Never empty.
pub fn crop_rect(img_w: u32, img_h: u32, bbox: &BoundingBox) -> (u32, u32, u32, u32) {
    let (iw, ih) = (img_w.max(1) as f32, img_h.max(1) as f32);
    let x0 = ((bbox.x - bbox.w * PAD) * iw).clamp(0.0, iw - 1.0);
    let y0 = ((bbox.y - bbox.h * PAD) * ih).clamp(0.0, ih - 1.0);
    let x1 = ((bbox.x + bbox.w * (1.0 + PAD)) * iw).clamp(x0 + 1.0, iw);
    let y1 = ((bbox.y + bbox.h * (1.0 + PAD)) * ih).clamp(y0 + 1.0, ih);
    let (x, y) = (x0.round() as u32, y0.round() as u32);
    let (x, y) = (
        x.min(img_w.saturating_sub(1)),
        y.min(img_h.saturating_sub(1)),
    );
    let w = ((x1.round() as u32).saturating_sub(x)).max(1);
    let h = ((y1.round() as u32).saturating_sub(y)).max(1);
    (x, y, w.min(img_w - x), h.min(img_h - y))
}

/// Letterbox `crop` centred into an [`INPUT`]² square on the ImageNet mean
/// colour (which normalises to 0), so the animal is never cut off or stretched.
pub fn square(crop: &DynamicImage) -> RgbImage {
    let (w, h) = crop.dimensions();
    let scale = INPUT as f32 / w.max(h).max(1) as f32;
    let nw = ((w as f32 * scale).round() as u32).clamp(1, INPUT);
    let nh = ((h as f32 * scale).round() as u32).clamp(1, INPUT);
    let resized = crop.resize_exact(nw, nh, FilterType::CatmullRom).to_rgb8();
    let mean = Rgb([
        (MEAN[0] * 255.0).round() as u8,
        (MEAN[1] * 255.0).round() as u8,
        (MEAN[2] * 255.0).round() as u8,
    ]);
    let mut out = RgbImage::from_pixel(INPUT, INPUT, mean);
    image::imageops::overlay(
        &mut out,
        &resized,
        ((INPUT - nw) / 2) as i64,
        ((INPUT - nh) / 2) as i64,
    );
    out
}

fn tensor(sq: &RgbImage) -> ndarray::Array4<f32> {
    let n = INPUT as usize;
    let mut input = ndarray::Array4::<f32>::zeros((1, 3, n, n));
    for (x, y, p) in sq.enumerate_pixels() {
        for c in 0..3 {
            input[[0, c, y as usize, x as usize]] = (p[c] as f32 / 255.0 - MEAN[c]) / STD[c];
        }
    }
    input
}

/// L2-normalise; `None` for a zero or non-finite vector.
pub fn l2(v: &[f32]) -> Option<Vec<f32>> {
    let n = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    (n.is_finite() && n > 1e-9).then(|| v.iter().map(|x| x / n).collect())
}

/// Embed the animal inside `bbox` (normalised to `img`). The result is
/// L2-normalised, [`DIM`] long.
pub fn run(
    img: &DynamicImage,
    bbox: &BoundingBox,
    session: &mut Session,
) -> anyhow::Result<Vec<f32>> {
    let (x, y, w, h) = crop_rect(img.width(), img.height(), bbox);
    let sq = square(&img.crop_imm(x, y, w, h));
    let t = ort::value::Tensor::from_array(tensor(&sq))
        .map_err(|e| anyhow::anyhow!("dinov2 tensor: {e}"))?;
    let outputs = session
        .run(ort::inputs![t])
        .map_err(|e| anyhow::anyhow!("dinov2 run: {e}"))?;
    let (_shape, data) = outputs[0]
        .try_extract_tensor::<f32>()
        .map_err(|e| anyhow::anyhow!("dinov2 output: {e}"))?;
    if data.len() < DIM {
        anyhow::bail!("dinov2 output has {} values, expected ≥ {DIM}", data.len());
    }
    l2(&data[..DIM]).ok_or_else(|| anyhow::anyhow!("dinov2 CLS embedding is zero / non-finite"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bb(x: f32, y: f32, w: f32, h: f32) -> BoundingBox {
        BoundingBox { x, y, w, h }
    }

    #[test]
    fn crop_pads_ten_percent_and_stays_inside_the_image() {
        // 1000×500 image, box (0.2, 0.2, 0.5, 0.4) ⇒ px (200,100) 500×200;
        // pad 10 % ⇒ (150, 80) 600×240.
        assert_eq!(
            crop_rect(1000, 500, &bb(0.2, 0.2, 0.5, 0.4)),
            (150, 80, 600, 240)
        );
        // A box touching the corner is clamped, not shifted.
        assert_eq!(
            crop_rect(100, 100, &bb(0.0, 0.0, 1.0, 1.0)),
            (0, 0, 100, 100)
        );
        // A degenerate box still yields ≥ 1 px inside the image.
        let (x, y, w, h) = crop_rect(10, 10, &bb(1.0, 1.0, 0.0, 0.0));
        assert!(w >= 1 && h >= 1 && x + w <= 10 && y + h <= 10);
    }

    #[test]
    fn square_letterboxes_without_stretching() {
        // 200×100 white ⇒ 224×112 band centred vertically, mean-colour bars.
        let img = DynamicImage::ImageRgb8(RgbImage::from_pixel(200, 100, Rgb([255, 255, 255])));
        let sq = square(&img);
        assert_eq!(sq.dimensions(), (INPUT, INPUT));
        assert_eq!(sq.get_pixel(112, 112), &Rgb([255, 255, 255]));
        assert_eq!(sq.get_pixel(112, 10), &Rgb([124, 116, 104]));
        // The mean colour normalises to ~0 so the bars carry no signal.
        let t = tensor(&sq);
        assert!(t[[0, 0, 10, 112]].abs() < 0.01 && t[[0, 2, 10, 112]].abs() < 0.01);
    }

    #[test]
    fn l2_rejects_zero_and_nan() {
        assert!(l2(&[0.0, 0.0]).is_none());
        assert!(l2(&[f32::NAN, 1.0]).is_none());
        let v = l2(&[3.0, 4.0]).unwrap();
        assert!((v[0] - 0.6).abs() < 1e-6 && (v[1] - 0.8).abs() < 1e-6);
    }
}
