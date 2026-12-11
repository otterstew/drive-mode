package com.thewishingstream.drive

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

// Android 15 draws apps edge to edge, so each screen pads itself clear of the
// status bar, navigation bar, notch and keyboard (1.21, 11 Dec 2026: the bottom
// of Settings was hidden under the navigation bar on Stewart's phone).
fun View.padForSystemBars() = apply {
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        v.setPadding(b.left, b.top, b.right, b.bottom)
        insets
    }
}
