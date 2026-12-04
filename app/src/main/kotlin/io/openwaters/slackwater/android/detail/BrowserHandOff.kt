package io.openwaters.slackwater.android.detail

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** The [handlers] in the order to try them: the user's default browser first when it is one of them, and never [self]. */
internal fun browserPackages(default: String?, handlers: List<String>, self: String): List<String> =
    (listOfNotNull(default) + handlers).filter { it != self && it in handlers }.distinct()

internal fun browserIntents(context: Context, link: Uri): List<Intent> {
    val packages = context.packageManager
    // No host, so only apps that take any web page answer; an app that claims its own site's links does not.
    val anyPage = Intent(Intent.ACTION_VIEW, Uri.parse("https://")).addCategory(Intent.CATEGORY_BROWSABLE)
    @Suppress("DEPRECATION")
    val default = packages.resolveActivity(anyPage, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    @Suppress("DEPRECATION")
    val handlers = packages.queryIntentActivities(anyPage, PackageManager.MATCH_ALL or PackageManager.MATCH_DEFAULT_ONLY)
        .map { it.activityInfo.packageName }
    // Naming the browser keeps a verified build, the default handler for its own links, from being handed the link again.
    return browserPackages(default, handlers, context.packageName).map {
        Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(it)
            // The browser's own task: the activity that hands the link over removes its task as it leaves.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal fun openInBrowser(context: Context, link: Uri): Boolean = browserIntents(context, link).any { intent ->
    try { context.startActivity(intent); true } catch (_: ActivityNotFoundException) { false }
}
