package com.pinyinpeek.pleco

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast

/**
 * Opens text in the Pleco dictionary. Pleco has no documented way to add a flashcard
 * from another app; its own entry screen has the button for that.
 */
object PlecoIntegration {

    fun lookUp(context: Context, chinese: String) {
        val uri = Uri.Builder().scheme("plecoapi").authority("x-callback-url").appendPath("s")
            .appendQueryParameter("q", chinese).build()
        // No resolveActivity() check: Android hides other apps from it, so it
        // reports Pleco as missing even when it is installed.
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w("PinyinPeek", "pleco: not installed")
            Toast.makeText(context, "Pleco isn't installed", Toast.LENGTH_SHORT).show()
        }
    }
}
