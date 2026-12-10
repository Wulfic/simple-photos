package com.simplephotos.data.remote

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.simplephotos.data.remote.dto.AddSharedPhotosBatchRequest
import com.simplephotos.data.remote.dto.SharedAlbumInfo
import com.simplephotos.data.remote.dto.SharedAlbumPhoto
import com.simplephotos.data.remote.dto.SharedBatchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q12c — the sharing DTOs parse what the server actually sends. The JSON is
 * captured verbatim from the local rig (session 40, `dev` server), not written
 * from the struct, so a renamed field on either side fails here. Gson is the
 * converter Retrofit uses (`GsonConverterFactory.create()`, default Gson).
 */
class SharingDtoContractTest {
    private val gson = Gson()

    @Test
    fun `album list row carries the cover ref`() {
        val json = """[{"id":"4f529f0d-709f-4e3a-ba29-ae35f04cff38","name":"Rig Trip 25147","owner_username":"alice",
            "is_owner":true,"photo_count":20,"member_count":0,"cover_photo_ref":"6bc415e3-239d-4e06-969e-d61acb2f1c37",
            "created_at":"2026-12-09T10:48:45.156775029+00:00"},
            {"id":"x","name":"Empty","owner_username":"bob","is_owner":false,"photo_count":0,"member_count":1,
            "cover_photo_ref":null,"created_at":"2026-12-09T10:48:45+00:00"}]"""
        val list: List<SharedAlbumInfo> = gson.fromJson(json, object : TypeToken<List<SharedAlbumInfo>>() {}.type)
        assertEquals("6bc415e3-239d-4e06-969e-d61acb2f1c37", list[0].coverPhotoRef)
        assertTrue(list[0].isOwner)
        assertNull(list[1].coverPhotoRef)
        assertFalse(list[1].isOwner)
    }

    @Test
    fun `photo row carries every grid and viewer field`() {
        val json = """[{"id":"be22d034-7184-475e-a53f-e6549d58d303","photo_ref":"6bc415e3-239d-4e06-969e-d61acb2f1c37",
            "ref_type":"photo","added_at":"2026-12-09T10:48:51.757729302+00:00",
            "added_by_user_id":"c3bcba6a-5304-415d-ad55-ee58cb817d3f","added_by_username":"alice",
            "owner_user_id":"c3bcba6a-5304-415d-ad55-ee58cb817d3f","filename":"alice-19.jpg","mime_type":"image/jpeg",
            "media_type":"photo","width":900,"height":1350,"taken_at":"2026-12-09T10:42:23.405Z",
            "created_at":"2026-12-09T10:42:23.405Z","duration_secs":null,"photo_subtype":null,"crop_metadata":null,
            "can_remove":true},
            {"id":"e2","photo_ref":"p2","ref_type":"photo","added_at":"t","added_by_user_id":null,
            "added_by_username":null,"owner_user_id":"o","filename":"clip.mp4","mime_type":"video/mp4",
            "media_type":"video","width":1920,"height":1080,"taken_at":null,"created_at":"t","duration_secs":12.5,
            "photo_subtype":null,"crop_metadata":"{\"rotate\":90}","can_remove":false}]"""
        val list: List<SharedAlbumPhoto> = gson.fromJson(json, object : TypeToken<List<SharedAlbumPhoto>>() {}.type)
        val p = list[0]
        assertEquals("be22d034-7184-475e-a53f-e6549d58d303", p.id)
        assertEquals("6bc415e3-239d-4e06-969e-d61acb2f1c37", p.photoRef)
        assertEquals("alice", p.addedByUsername)
        assertEquals("alice-19.jpg", p.filename)
        assertEquals("image/jpeg", p.mimeType)
        assertEquals("photo", p.mediaType)
        assertEquals(900, p.width)
        assertEquals(1350, p.height)
        assertEquals("2026-12-09T10:42:23.405Z", p.takenAt)
        assertTrue(p.canRemove)
        val v = list[1]
        assertEquals(12.5, v.durationSecs!!, 0.0)
        assertEquals("{\"rotate\":90}", v.cropMetadata)
        assertNull(v.addedByUsername)
        assertFalse(v.canRemove)
    }

    @Test
    fun `batch request and response match the server`() {
        assertEquals(
            """{"photo_refs":["a","b"]}""",
            gson.toJson(AddSharedPhotosBatchRequest(listOf("a", "b"))),
        )
        val r = gson.fromJson(
            """{"added":0,"already":0,"refused":[{"photo_ref":"no-such-photo-q12c","reason":"not_owned"}]}""",
            SharedBatchResult::class.java,
        )
        assertEquals(0, r.added)
        assertEquals("not_owned", r.refused.single().reason)
        assertEquals("no-such-photo-q12c", r.refused.single().photoRef)
    }
}
