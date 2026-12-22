package com.music.mini.ui

import android.app.Activity

/**
 * TCL feature phones (TCL Flip 2 / Dumbphone 2, TCL 4058G) add a soft-key label bar to the bottom of
 * every window: android.widget.MenuBar, reached with Activity.getMenuBar(). TCL's own apps label it with
 * setSoftKeyName(position, text), 0 = left, 1 = middle (OK), 2 = right. Left unlabelled it's a black
 * strip under our own soft keys, so on those phones the labels go there and ours are hidden.
 * Not a public API: reached by reflection, and on any other phone it simply isn't there.
 */
object TclMenuBar {
    fun label(activity: Activity, left: String, center: String, right: String): Boolean = runCatching {
        val bar = activity.javaClass.getMethod("getMenuBar").invoke(activity) ?: return false
        val set = bar.javaClass.getMethod("setSoftKeyName", Int::class.javaPrimitiveType, String::class.java)
        set.invoke(bar, 0, left)
        set.invoke(bar, 1, center)
        set.invoke(bar, 2, right)
        true
    }.getOrDefault(false)
}
