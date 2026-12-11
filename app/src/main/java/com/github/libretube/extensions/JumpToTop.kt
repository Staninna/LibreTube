package com.github.libretube.extensions

import android.view.View
import androidx.core.view.allViews
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout

/**
 * Jump the list straight back to its first item, without animating through every item above.
 * A smooth scroll from deep in a long feed takes minutes.
 */
fun RecyclerView.jumpToTop() {
    stopScroll()
    scrollToPosition(0)
}

/**
 * Show the collapsed toolbar of [root] again (e.g. the feed's filter bar), so the list really
 * shows its top.
 */
fun expandAppBars(root: View) {
    root.allViews.filterIsInstance<AppBarLayout>().forEach { it.setExpanded(true, false) }
}
