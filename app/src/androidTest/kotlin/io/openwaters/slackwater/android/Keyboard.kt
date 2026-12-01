package io.openwaters.slackwater.android

import android.app.Activity
import android.graphics.Rect
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario

/**
 * How far the on-screen keyboard reaches above the system bars, in pixels, measured from the window's visible frame,
 * which the platform shrinks for the keyboard whatever the activity's soft-input mode. Zero when it is closed.
 */
fun Activity.keyboardPixels(): Int {
    val decor = window.decorView
    val visible = Rect().also(decor::getWindowVisibleDisplayFrame)
    return (decor.height - visible.bottom - systemBarsBottom()).coerceAtLeast(0)
}

/** The system bars' bottom inset, in pixels. */
fun Activity.systemBarsBottom(): Int = requireNotNull(ViewCompat.getRootWindowInsets(window.decorView))
    .getInsets(WindowInsetsCompat.Type.systemBars()).bottom

/** Runs [read] on the activity's main thread and returns its value. */
fun <A : Activity, T> ActivityScenario<A>.read(read: (A) -> T): T {
    var value: Result<T>? = null
    onActivity { value = runCatching { read(it) } }
    return requireNotNull(value).getOrThrow()
}
