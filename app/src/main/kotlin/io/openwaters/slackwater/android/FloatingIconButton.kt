package io.openwaters.slackwater.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

/**
 * A round, icon-only button floating over the list or the map: List §10's 56-unit circle, which is also Material's
 * standard floating action button size. [description] is what TalkBack reads.
 */
@Composable
internal fun FloatingIconButton(@DrawableRes icon: Int, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    FloatingActionButton(onClick = onClick, modifier = modifier, shape = CircleShape) {
        Icon(painterResource(icon), contentDescription = description)
    }
}
