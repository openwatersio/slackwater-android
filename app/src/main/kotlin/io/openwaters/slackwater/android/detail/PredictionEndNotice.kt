package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.R

/**
 * The end-of-prediction notice, which takes the alert line's row while the selection sits at the end of the source's
 * prediction (alerts §7, scrubber §12.6 at slackwater-ios e8e3c13), as iOS's `EndOfPredictionNotice` does. It is a
 * notice, not a control: nothing to press. The emoji is decorative, so TalkBack reads only the sentence.
 */
@Composable
internal fun PredictionEndNotice() {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("detailPredictionEnd").semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("🌫️", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.prediction_end), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
