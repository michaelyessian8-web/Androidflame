package com.flametv.ui

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

/**
 * Screen adaptation shared by all screens.
 *
 * The same UI runs on an Android TV box (leanback, landscape, D-pad) and on a
 * phone (portrait/landscape, touch). TV / large window -> roomy TV layout with a
 * side rail; compact phone window -> phone layout with tighter padding and a
 * bottom navigation bar. Orientation itself is unrestricted in the manifest, so
 * rotating a phone recomposes everything through these helpers automatically.
 */
@Composable
fun isTvOrLargeScreen(): Boolean {
    val config = LocalConfiguration.current
    val isTv = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    return isTv || config.screenWidthDp >= 600
}

/** True on a compact (phone portrait) window. */
@Composable
fun isCompactWidth(): Boolean = !isTvOrLargeScreen()

/** Standard horizontal page padding: 48dp on TV/large, 16dp on phones. */
@Composable
fun pagePadding() = if (isTvOrLargeScreen()) 48.dp else 16.dp
