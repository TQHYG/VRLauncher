package com.tqhyg.vrlauncher.data

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.icu.text.Transliterator

data class AppInfo(
    val label: String,
    val packageName: String,
    val activityName: String,
    val icon: Bitmap?,
    val initialLetter: Char,
    val defaultPortrait: Boolean = true
)

object AppRepository {

    private val hanToLatin: Transliterator? by lazy {
        runCatching { Transliterator.getInstance("Han-Latin; Latin-ASCII") }.getOrNull()
    }

    fun loadLaunchableApps(context: Context): List<AppInfo> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        return resolveInfos
            .filter { it.activityInfo.packageName != context.packageName }
            .map { info ->
                val label = info.loadLabel(pm)?.toString() ?: info.activityInfo.packageName
                val iconBitmap = runCatching { drawableToBitmap(info.loadIcon(pm), 96) }.getOrNull()
                val defaultPortrait = isDefaultPortrait(info.activityInfo.screenOrientation)
                AppInfo(
                    label = label,
                    packageName = info.activityInfo.packageName,
                    activityName = info.activityInfo.name,
                    icon = iconBitmap,
                    initialLetter = computeInitialLetter(label),
                    defaultPortrait = defaultPortrait
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(compareBy<AppInfo> { if (it.initialLetter == '#') 1 else 0 }
                .thenBy { it.initialLetter }
                .thenBy { it.label.lowercase() })
    }

    private fun isDefaultPortrait(screenOrientation: Int): Boolean {
        return when (screenOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE -> false
            else -> true
        }
    }

    private fun computeInitialLetter(label: String): Char {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return '#'
        val firstChar = trimmed[0]
        if (firstChar in 'A'..'Z') return firstChar
        if (firstChar in 'a'..'z') return firstChar.uppercaseChar()

        val transliterated = runCatching {
            hanToLatin?.transliterate(trimmed.substring(0, 1))
        }.getOrNull().orEmpty().trim()
        val latin = transliterated.firstOrNull { it in 'A'..'Z' || it in 'a'..'z' }
        return latin?.uppercaseChar() ?: '#'
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return Bitmap.createScaledBitmap(drawable.bitmap, sizePx, sizePx, true)
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }
}
