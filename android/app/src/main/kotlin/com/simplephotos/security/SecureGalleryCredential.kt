package com.simplephotos.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * The account password kept (encrypted) so the secure-album gate can unlock
 * after a biometric match. One owner for the file name and key, which used to
 * be typed out at three call sites.
 *
 * It is the user's ACCOUNT password, so it must not outlive the session that
 * stored it: [clear] runs on logout as well as when Biometric Lock is turned
 * off (N5). Every failure is logged; none is fatal to the caller.
 */
object SecureGalleryCredential {
    private const val TAG = "SecureGalleryCredential"
    private const val FILE = "secure_gallery_prefs"
    private const val KEY = "gallery_password"

    private fun prefs(context: Context): SharedPreferences? = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (e: Exception) {
        Log.e(TAG, "cannot open the encrypted credential store", e)
        null
    }

    fun read(context: Context): String? = prefs(context)?.getString(KEY, null)

    /** @return false when the credential could not be stored. */
    fun store(context: Context, password: String): Boolean {
        val ok = prefs(context)?.edit()?.putString(KEY, password)?.commit() ?: false
        if (!ok) Log.e(TAG, "could not store the secure-album credential; biometric unlock will ask for the password")
        return ok
    }

    /**
     * Remove the stored password. When the encrypted store cannot even be
     * opened, the whole file is deleted instead — a credential that cannot be
     * read back must not be left behind either.
     */
    fun clear(context: Context) {
        val removed = prefs(context)?.edit()?.remove(KEY)?.commit() ?: false
        if (removed) return
        val deleted = context.deleteSharedPreferences(FILE)
        if (deleted) {
            Log.w(TAG, "credential store unreadable; deleted the file instead")
        } else {
            Log.e(TAG, "could not clear the secure-album credential")
        }
    }
}
