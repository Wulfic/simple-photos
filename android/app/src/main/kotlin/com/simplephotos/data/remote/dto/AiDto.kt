/**
 * AI feature DTOs — face clusters, object classification, pet clusters,
 * AI status / toggle / reprocess controls.
 */
package com.simplephotos.data.remote.dto

import com.google.gson.annotations.SerializedName

// Mirrors server `AiStatusResponse` (server/src/ai/models.rs).
data class AiStatusResponse(
    val enabled: Boolean,
    @SerializedName("gpu_available") val gpuAvailable: Boolean = false,
    @SerializedName("photos_processed") val photosProcessed: Int = 0,
    @SerializedName("photos_pending") val photosPending: Int = 0,
    @SerializedName("face_detections") val faceDetections: Int = 0,
    @SerializedName("face_clusters") val faceClusters: Int = 0,
    @SerializedName("object_detections") val objectDetections: Int = 0,
    @SerializedName("pet_detections") val petDetections: Int = 0,
    @SerializedName("pet_clusters") val petClusters: Int = 0,
    @SerializedName("face_model_loaded") val faceModelLoaded: Boolean = false,
    @SerializedName("object_model_loaded") val objectModelLoaded: Boolean = false,
    @SerializedName("degraded_mode") val degradedMode: Boolean = false,
    @SerializedName("allow_heuristic_fallback") val allowHeuristicFallback: Boolean = false,
) {
    /** Convenience: total = processed + pending. */
    val totalPhotos: Int get() = photosProcessed + photosPending

    /** Convenience: at least one ONNX model is loaded. */
    val modelsLoaded: Boolean get() = faceModelLoaded || objectModelLoaded
}

data class AiToggleRequest(val enabled: Boolean)

// Server `AiReprocessRequest` — optional list of specific photo IDs.
data class AiReprocessRequest(
    @SerializedName("photo_ids") val photoIds: List<String>? = null,
)

// Server reprocess returns `{ cleared, message }`.
data class AiReprocessResponse(
    val cleared: Int = 0,
    val message: String? = null,
)

// ── Face clusters ───────────────────────────────────────────────────────────

// Mirrors server `FaceClusterSummary` (bare array from GET /api/ai/faces).
data class FaceCluster(
    val id: Long,
    val label: String? = null,
    @SerializedName("photo_count") val photoCount: Int,
    /** Representative photo id used as the cluster thumbnail. */
    val representative: String? = null,
    /** Representative face bbox (normalised 0–1) — crops the People tile to the
     *  face. Null when the server couldn't resolve a detection. */
    @SerializedName("rep_bbox_x") val repBboxX: Double? = null,
    @SerializedName("rep_bbox_y") val repBboxY: Double? = null,
    @SerializedName("rep_bbox_w") val repBboxW: Double? = null,
    @SerializedName("rep_bbox_h") val repBboxH: Double? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
)

// Server `MergeFacesRequest { cluster_ids: [i64], label? }`: ids[0] remains.
// `label` only when the user picked between two names (O2); Gson omits null.
data class FaceClusterMergeRequest(
    @SerializedName("cluster_ids") val clusterIds: List<Long>,
    val label: String? = null,
)

// Server `ai::merge::MergeOutcome` — people and pets.
data class ClusterMergeResult(
    @SerializedName("merged_into") val mergedInto: Long,
    @SerializedName("photo_count") val photoCount: Int,
    @SerializedName("merge_id") val mergeId: String,
    val label: String? = null,
    @SerializedName("faces_moved") val facesMoved: Int = 0,
)

// Server `MergeUndoRequest { merge_id }`.
data class ClusterMergeUndoRequest(@SerializedName("merge_id") val mergeId: String)

// Server `ai::merge::UndoOutcome`.
data class ClusterMergeUndoResult(
    @SerializedName("merge_id") val mergeId: String,
    @SerializedName("restored_clusters") val restoredClusters: Int,
    @SerializedName("restored_faces") val restoredFaces: Int,
    /** Faces moved elsewhere after the merge — left where they are. */
    @SerializedName("skipped_faces") val skippedFaces: Int,
    @SerializedName("target_label_restored") val targetLabelRestored: Boolean,
)

// Server `ai::suggestions::MergeSuggestion`: `target` remains on "Same person".
data class FaceSuggestion(
    val target: FaceCluster,
    val other: FaceCluster,
    val similarity: Double,
)

// Same, for pets (O3): one species, new-model detections only.
data class PetSuggestion(
    val target: PetCluster,
    val other: PetCluster,
    val similarity: Double,
)

// Server `DismissPairRequest { a, b }` — "Not the same" (people and pets).
data class FaceSuggestionDismissRequest(val a: Long, val b: Long)

// Server `SplitFacesRequest { detection_ids: [i64] }`.
data class FaceClusterSplitRequest(
    @SerializedName("detection_ids") val detectionIds: List<Long>,
)

data class FaceClusterRenameRequest(val name: String)

// Mirrors server `FaceDetectionRecord` (bare array from .../photos).
data class FaceClusterPhotoEntry(
    val id: Long = 0,
    @SerializedName("photo_id") val photoId: String,
    @SerializedName("cluster_id") val clusterId: Long? = null,
    @SerializedName("bbox_x") val bboxX: Double = 0.0,
    @SerializedName("bbox_y") val bboxY: Double = 0.0,
    @SerializedName("bbox_w") val bboxW: Double = 0.0,
    @SerializedName("bbox_h") val bboxH: Double = 0.0,
    val confidence: Double? = null,
    @SerializedName("created_at") val createdAt: String? = null,
)

// Mirrors server `PhotoFaceRecord` (bare array from GET
// /api/ai/photos/{photo_id}/faces) — the faces in one photo with their current
// person label, used by the manual reassignment UI.
data class PhotoFace(
    val id: Long,
    @SerializedName("cluster_id") val clusterId: Long? = null,
    @SerializedName("cluster_label") val clusterLabel: String? = null,
    @SerializedName("bbox_x") val bboxX: Double = 0.0,
    @SerializedName("bbox_y") val bboxY: Double = 0.0,
    @SerializedName("bbox_w") val bboxW: Double = 0.0,
    @SerializedName("bbox_h") val bboxH: Double = 0.0,
    val confidence: Double = 0.0,
)

// Server `AssignFaceRequest { detection_id, cluster_id }`.
data class FaceAssignRequest(
    @SerializedName("detection_id") val detectionId: Long,
    @SerializedName("cluster_id") val clusterId: Long,
)

// ── Object classes ──────────────────────────────────────────────────────────

// Mirrors server `ObjectClassSummary` (bare array from GET /api/ai/objects).
data class ObjectClass(
    @SerializedName("class_name") val className: String,
    @SerializedName("photo_count") val photoCount: Int,
    @SerializedName("avg_confidence") val avgConfidence: Double = 0.0,
)

// Mirrors server `ObjectDetectionRecord` (bare array from .../photos).
data class ObjectClassPhotoEntry(
    val id: Long = 0,
    @SerializedName("photo_id") val photoId: String,
    @SerializedName("class_name") val className: String? = null,
    val confidence: Double? = null,
    @SerializedName("bbox_x") val bboxX: Double = 0.0,
    @SerializedName("bbox_y") val bboxY: Double = 0.0,
    @SerializedName("bbox_w") val bboxW: Double = 0.0,
    @SerializedName("bbox_h") val bboxH: Double = 0.0,
    @SerializedName("created_at") val createdAt: String? = null,
)

// ── Pet clusters ────────────────────────────────────────────────────────────

// Mirrors server `PetClusterSummary` (bare array from GET /api/ai/pets).
data class PetCluster(
    val id: Long,
    val label: String? = null,
    val species: String = "",
    @SerializedName("photo_count") val photoCount: Int,
    /** Representative photo id used as the cluster thumbnail. */
    val representative: String? = null,
    /** Representative animal bbox (normalised 0–1) — frames the Pets tile the
     *  way [FaceCluster]'s does the People tile. Null when the server has no
     *  box for that photo (processed before migration 039). */
    @SerializedName("rep_bbox_x") val repBboxX: Double? = null,
    @SerializedName("rep_bbox_y") val repBboxY: Double? = null,
    @SerializedName("rep_bbox_w") val repBboxW: Double? = null,
    @SerializedName("rep_bbox_h") val repBboxH: Double? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
)

// Pet merge shares the server `MergeFacesRequest { cluster_ids: [i64] }` shape.
data class PetClusterMergeRequest(
    @SerializedName("cluster_ids") val clusterIds: List<Long>,
    val label: String? = null,
)

data class PetClusterRenameRequest(val name: String)

// Mirrors server `PetDetectionRecord` (bare array from .../photos).
data class PetClusterPhotoEntry(
    val id: Long = 0,
    @SerializedName("photo_id") val photoId: String,
    @SerializedName("cluster_id") val clusterId: Long? = null,
    val species: String? = null,
    val confidence: Double? = null,
    @SerializedName("created_at") val createdAt: String? = null,
)
