package com.simplephotos.ui.screens.securegallery

/**
 * Q1: what system Back does inside an open secure album.
 *
 * The album, its pickers, its selection and the viewer are all in-screen state
 * of the single `secure_gallery` route, so without a handler Back pops the whole
 * route and drops the user in the regular gallery. Back peels one layer at a
 * time instead, innermost first, and only the last step closes the album —
 * which lands on the Secure Gallery list, still unlocked.
 */
enum class SecureBackStep {
    /** The add-photos picker's Albums tab has an album open → back to its album list. */
    CLOSE_PICKER_ALBUM,
    /** The add-photos picker (regular gallery → secure) is open → close it. */
    CLOSE_ADD_PICKER,
    /** The add-from-Secure-Gallery picker (into an album) is open → close it. */
    CLOSE_LIBRARY_PICKER,
    /** Grid multi-select is on → leave it. */
    EXIT_SELECTION,
    /** Nothing else open → close the album, back to the Secure Gallery list. */
    CLOSE_ALBUM,
}

object SecureBack {
    fun detailBackStep(
        addPickerOpen: Boolean,
        pickerAlbumOpen: Boolean,
        libraryPickerOpen: Boolean,
        selecting: Boolean,
    ): SecureBackStep = when {
        // The two pickers are exclusive on screen; the library picker wins the
        // render (`if (showMovePicker) … else if (showAddPhotos)`), so it wins here.
        libraryPickerOpen -> SecureBackStep.CLOSE_LIBRARY_PICKER
        addPickerOpen && pickerAlbumOpen -> SecureBackStep.CLOSE_PICKER_ALBUM
        addPickerOpen -> SecureBackStep.CLOSE_ADD_PICKER
        selecting -> SecureBackStep.EXIT_SELECTION
        else -> SecureBackStep.CLOSE_ALBUM
    }
}
