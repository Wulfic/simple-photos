/**
 * AI features repository — face/object/pet clusters and global AI controls.
 */
package com.simplephotos.data.repository

import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.remote.dto.*
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AiRepository @Inject constructor(private val api: ApiService) {

    suspend fun status(): AiStatusResponse = api.getAiStatus()

    suspend fun toggle(enabled: Boolean) {
        api.toggleAi(AiToggleRequest(enabled))
    }

    suspend fun reprocess(photoIds: List<String>? = null): AiReprocessResponse =
        api.reprocessAi(AiReprocessRequest(photoIds))

    // Face clusters
    suspend fun listFaceClusters(): List<FaceCluster> =
        api.listFaceClusters()

    suspend fun mergeFaceClusters(clusterIds: List<Long>) {
        api.mergeFaceClusters(FaceClusterMergeRequest(clusterIds))
    }

    suspend fun splitFaceCluster(detectionIds: List<Long>) {
        api.splitFaceCluster(FaceClusterSplitRequest(detectionIds))
    }

    suspend fun listFaceClusterPhotos(clusterId: String): List<FaceClusterPhotoEntry> =
        api.listFaceClusterPhotos(clusterId)

    /** Throws [RenameRejectedException] on a non-2xx (Retrofit won't, R2). */
    suspend fun renameFaceCluster(clusterId: String, name: String) {
        val resp = api.renameFaceCluster(clusterId, FaceClusterRenameRequest(name))
        requireRenameAccepted(resp.isSuccessful, resp.code())
    }

    /** Faces detected in one photo, with their current person labels. */
    suspend fun listPhotoFaces(photoId: String): List<PhotoFace> =
        api.listPhotoFaces(photoId)

    /** Manually move a face detection into a chosen person (cluster). */
    suspend fun assignFace(detectionId: Long, clusterId: Long) {
        api.assignFace(FaceAssignRequest(detectionId, clusterId))
    }

    // Object classes
    suspend fun listObjectClasses(): List<ObjectClass> =
        api.listObjectClasses()

    suspend fun listObjectClassPhotos(className: String): List<ObjectClassPhotoEntry> =
        api.listObjectClassPhotos(className)

    // Pet clusters
    suspend fun listPetClusters(): List<PetCluster> =
        api.listPetClusters()

    suspend fun mergePetClusters(clusterIds: List<Long>) {
        api.mergePetClusters(PetClusterMergeRequest(clusterIds))
    }

    suspend fun listPetClusterPhotos(clusterId: String): List<PetClusterPhotoEntry> =
        api.listPetClusterPhotos(clusterId)

    /** Throws [RenameRejectedException] on a non-2xx (Retrofit won't, R2). */
    suspend fun renamePetCluster(clusterId: String, name: String) {
        val resp = api.renamePetCluster(clusterId, PetClusterRenameRequest(name))
        requireRenameAccepted(resp.isSuccessful, resp.code())
    }
}

/**
 * The server refused a rename. `ApiService.rename*Cluster` return
 * `Response<Unit>`, and Retrofit does NOT throw for a non-2xx `Response` — so
 * before R2 (TODO §4f) a 404/500 came back as a normal return and
 * `performClusterRename` reported it as renamed.
 */
class RenameRejectedException(val code: Int) :
    java.io.IOException("Server refused the rename (HTTP $code)")

/** Throw [RenameRejectedException] unless the rename response is a 2xx. */
fun requireRenameAccepted(isSuccessful: Boolean, code: Int) {
    if (!isSuccessful) throw RenameRejectedException(code)
}
