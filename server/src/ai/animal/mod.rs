//! Pet detection and per-animal re-identification (O3).
//!
//! Two ONNX models, both Apache-2.0, both CPU-friendly:
//! - [`detect`] — YOLOX-s finds every dog and cat with a real box (the old
//!   path classified the whole photo with MobileNetV2 and reported a
//!   full-frame box, so a pet only counted when it filled the frame);
//! - [`embed`] — DINOv2-small embeds the boxed animal (the old "embedding" was
//!   the whole photo's ImageNet logits: scene + breed, never the individual).
//!
//! There is deliberately **no fallback** to the old logits: rows from a
//! different embedding space cannot be clustered together, so without both
//! models pet detection is simply off (logged once at WARN).
//!
//! Rows written by this pipeline carry [`MODEL`] in `pet_detections.model`.

pub mod detect;
pub mod embed;

use image::DynamicImage;
use sha2::{Digest, Sha256};
use std::path::Path;
use std::sync::{Arc, OnceLock};

use crate::ai::models::BoundingBox;
use crate::ai::session::SessionPool;

/// Value of `pet_detections.model` / `pet_scans.model` for this pipeline.
pub const MODEL: &str = "yolox-dinov2s";

/// One ONNX file the pet pipeline needs.
pub struct ModelFile {
    pub filename: &'static str,
    pub url: &'static str,
    pub sha256: &'static str,
    pub bytes: u64,
}

pub const DETECTOR: ModelFile = ModelFile {
    filename: "yolox_s.onnx",
    url: "https://github.com/Megvii-BaseDetection/YOLOX/releases/download/0.1.1rc0/yolox_s.onnx",
    sha256: "c5c2d13e59ae883e6af3b45daea64af4833a4951c92d116ec270d9ddbe998063",
    bytes: 35_858_002,
};

pub const EMBEDDER: ModelFile = ModelFile {
    filename: "dinov2_small.onnx",
    url: "https://huggingface.co/onnx-community/dinov2-small/resolve/main/onnx/model.onnx",
    sha256: "f22797eabf810a75e41de68d378541ebea372122b25c4ce3ef25ff618250c20a",
    bytes: 88_532_934,
};

struct PetModels {
    detector: Arc<SessionPool>,
    embedder: Arc<SessionPool>,
}

static MODELS: OnceLock<Option<PetModels>> = OnceLock::new();

/// sha256 of a file, lower-case hex.
fn sha256_file(path: &Path) -> std::io::Result<String> {
    let mut f = std::fs::File::open(path)?;
    let mut h = Sha256::new();
    std::io::copy(&mut f, &mut h)?;
    Ok(hex::encode(h.finalize()))
}

/// Make sure `m` is in `dir` with the expected digest, downloading it when
/// absent. The download goes to a `.part` file that is renamed only after the
/// digest matches, so a truncated or substituted file is never loaded. A
/// present file with the wrong digest is refused, not replaced.
pub fn ensure_model(dir: &Path, m: &ModelFile) -> Result<std::path::PathBuf, String> {
    let dest = dir.join(m.filename);
    if !dest.exists() {
        tracing::info!(
            file = m.filename,
            url = m.url,
            "pet model missing — downloading"
        );
        let part = dir.join(format!("{}.part", m.filename));
        let resp = reqwest::blocking::Client::builder()
            .timeout(std::time::Duration::from_secs(600))
            .redirect(reqwest::redirect::Policy::limited(10))
            .build()
            .and_then(|c| c.get(m.url).send())
            .and_then(|r| r.error_for_status())
            .map_err(|e| format!("download {}: {e}", m.filename))?;
        let bytes = resp
            .bytes()
            .map_err(|e| format!("download {}: {e}", m.filename))?;
        std::fs::write(&part, &bytes).map_err(|e| format!("write {}: {e}", part.display()))?;
        let got = sha256_file(&part).map_err(|e| format!("hash {}: {e}", part.display()))?;
        if got != m.sha256 {
            // The .part holds bytes we refuse to use; removing it is the
            // guard working, and it is re-downloadable.
            let _ = std::fs::remove_file(&part).map_err(|e| {
                tracing::warn!(file = %part.display(), "could not remove rejected download: {e}")
            });
            return Err(format!(
                "{}: downloaded sha256 {got} ≠ expected {}",
                m.filename, m.sha256
            ));
        }
        std::fs::rename(&part, &dest).map_err(|e| format!("rename {}: {e}", dest.display()))?;
        tracing::info!(
            file = m.filename,
            bytes = bytes.len(),
            "pet model downloaded and verified"
        );
    }
    let len = std::fs::metadata(&dest)
        .map_err(|e| format!("stat {}: {e}", dest.display()))?
        .len();
    if len != m.bytes {
        return Err(format!("{}: {len} bytes, expected {}", m.filename, m.bytes));
    }
    let got = sha256_file(&dest).map_err(|e| format!("hash {}: {e}", dest.display()))?;
    if got != m.sha256 {
        return Err(format!(
            "{}: sha256 {got} ≠ expected {}",
            m.filename, m.sha256
        ));
    }
    Ok(dest)
}

fn load(dir: &Path) -> Result<PetModels, String> {
    let det = ensure_model(dir, &DETECTOR)?;
    let emb = ensure_model(dir, &EMBEDDER)?;
    let detector = crate::ai::session::build_session_pool(&det)
        .map_err(|e| format!("load {}: {e}", DETECTOR.filename))?;
    let embedder = crate::ai::session::build_session_pool(&emb)
        .map_err(|e| format!("load {}: {e}", EMBEDDER.filename))?;
    Ok(PetModels {
        detector: Arc::new(detector),
        embedder: Arc::new(embedder),
    })
}

/// Load (downloading if needed) both pet models. Idempotent. On any failure
/// pet detection stays off for this process and the reason is logged at WARN.
pub fn init_pet_models(model_dir: &str) {
    MODELS.get_or_init(|| match load(Path::new(model_dir)) {
        Ok(m) => {
            tracing::info!(
                dir = model_dir,
                "pet models loaded (YOLOX-s + DINOv2-small)"
            );
            Some(m)
        }
        Err(e) => {
            tracing::warn!(
                dir = model_dir,
                "pet detection OFF — {e}. Place {} and {} in the model directory.",
                DETECTOR.filename,
                EMBEDDER.filename
            );
            None
        }
    });
}

/// True when both pet models are loaded.
pub fn available() -> bool {
    matches!(MODELS.get(), Some(Some(_)))
}

/// One dog or cat found in a photo.
#[derive(Debug, Clone)]
pub struct PetDetection {
    pub species: &'static str,
    pub confidence: f32,
    /// Normalised to the image the detector saw (EXIF-oriented).
    pub bbox: BoundingBox,
    /// L2-normalised, [`embed::DIM`] long.
    pub embedding: Vec<f32>,
}

/// Find and embed every dog and cat in `img`.
///
/// `Ok(None)` when the models are not loaded (pet detection off) — callers
/// must not record the photo as scanned in that case.
pub fn detect_pets(img: &DynamicImage) -> anyhow::Result<Option<Vec<PetDetection>>> {
    let Some(Some(models)) = MODELS.get() else {
        return Ok(None);
    };
    detect_with(img, &models.detector, &models.embedder).map(Some)
}

fn detect_with(
    img: &DynamicImage,
    detector: &SessionPool,
    embedder: &SessionPool,
) -> anyhow::Result<Vec<PetDetection>> {
    let boxes = {
        let handle = detector.acquire();
        let mut session = handle.lock().unwrap_or_else(|p| p.into_inner());
        detect::run(img, &mut session)?
    };
    let mut out = Vec::with_capacity(boxes.len());
    for b in boxes {
        let bbox = b.normalised(img.width(), img.height());
        let handle = embedder.acquire();
        let mut session = handle.lock().unwrap_or_else(|p| p.into_inner());
        let embedding = embed::run(img, &bbox, &mut session)?;
        out.push(PetDetection {
            species: b.species,
            confidence: b.score,
            bbox,
            embedding,
        });
    }
    Ok(out)
}

#[cfg(test)]
mod model_tests {
    //! Run against the real models:
    //! `SP_PET_MODEL_DIR=<dir with both .onnx> SP_PET_FIXTURES=<dir> cargo test
    //! --bin simple-photos-server animal::model_tests -- --ignored`
    //! Fixtures: `dog_bike.jpg` (YOLOX repo `assets/dog.jpg`), `samoyed.jpg`
    //! (pytorch/hub `images/dog.jpg`), `chelsea.png` (scikit-image data).
    use super::*;

    fn models() -> PetModels {
        let dir = std::env::var("SP_PET_MODEL_DIR").expect("SP_PET_MODEL_DIR");
        load(Path::new(&dir)).expect("pet models load")
    }

    fn fixture(name: &str) -> DynamicImage {
        let dir = std::env::var("SP_PET_FIXTURES").expect("SP_PET_FIXTURES");
        image::open(Path::new(&dir).join(name)).expect("fixture decodes")
    }

    #[test]
    #[ignore = "needs the two pet ONNX models + fixture images"]
    fn finds_dogs_and_cats_and_tells_individuals_apart() {
        let m = models();
        let run = |n: &str| detect_with(&fixture(n), &m.detector, &m.embedder).unwrap();
        let bike = run("dog_bike.jpg");
        let samoyed = run("samoyed.jpg");
        let cat = run("chelsea.png");
        assert_eq!(bike.len(), 1, "{bike:?}");
        assert_eq!(bike[0].species, "dog");
        assert!(
            bike[0].bbox.w < 0.5,
            "a real box, not the full frame: {:?}",
            bike[0].bbox
        );
        assert_eq!(samoyed[0].species, "dog");
        assert_eq!(cat[0].species, "cat");

        let sim = |a: &[f32], b: &[f32]| a.iter().zip(b).map(|(x, y)| x * y).sum::<f32>();
        // The same animal, mirrored, must score far above two different dogs.
        let flipped =
            DynamicImage::ImageRgba8(image::imageops::flip_horizontal(&fixture("samoyed.jpg")));
        let again = detect_with(&flipped, &m.detector, &m.embedder).unwrap();
        let same = sim(&samoyed[0].embedding, &again[0].embedding);
        let two_dogs = sim(&samoyed[0].embedding, &bike[0].embedding);
        let dog_cat = sim(&samoyed[0].embedding, &cat[0].embedding);
        assert!(same > 0.75, "same dog {same}");
        assert!(two_dogs < 0.5, "two dogs {two_dogs}");
        assert!(dog_cat < 0.2, "dog vs cat {dog_cat}");
    }
}
