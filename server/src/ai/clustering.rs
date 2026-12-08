//! Embedding helpers shared by clustering code.
//!
//! The single-link `cluster_faces` that lived here was removed in O3
//! (2026-12-08): faces moved to `face_clustering` in N8 and pets followed in
//! O3; its union-find chaining was one cause of different pets being merged.

use crate::ai::face::cosine_similarity;

/// Compute the average (centroid) embedding for a group of face embeddings.
#[allow(dead_code)] // Part of planned incremental clustering enhancement
pub fn centroid_embedding(embeddings: &[&[f32]]) -> Vec<f32> {
    if embeddings.is_empty() {
        return vec![];
    }
    let dim = embeddings[0].len();
    let mut centroid = vec![0.0f32; dim];
    for emb in embeddings {
        for (i, v) in emb.iter().enumerate() {
            if i < dim {
                centroid[i] += v;
            }
        }
    }
    let n = embeddings.len() as f32;
    for v in &mut centroid {
        *v /= n;
    }

    // L2 normalise
    let norm: f32 = centroid.iter().map(|v| v * v).sum::<f32>().sqrt();
    if norm > 1e-6 {
        for v in &mut centroid {
            *v /= norm;
        }
    }

    centroid
}

/// Determine if a face embedding is close enough to an existing cluster
/// (represented by its centroid) to be assigned to that cluster.
#[allow(dead_code)] // Part of planned incremental clustering enhancement
pub fn should_assign_to_cluster(
    face_embedding: &[f32],
    cluster_centroid: &[f32],
    threshold: f32,
) -> bool {
    cosine_similarity(face_embedding, cluster_centroid) >= threshold
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_centroid() {
        let e1 = vec![1.0, 0.0];
        let e2 = vec![0.0, 1.0];
        let centroid = centroid_embedding(&[&e1, &e2]);
        assert_eq!(centroid.len(), 2);
        // Should be normalised: [0.707, 0.707] approximately
        assert!((centroid[0] - centroid[1]).abs() < 0.01);
    }
}
