package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * The end-of-prediction notice, which takes the alert line's row while the selection sits at the end of the source's
 * prediction (alerts §7, scrubber §12.6 at slackwater-ios e8e3c13). It is a notice, not a control: nothing to press.
 * The emoji is decorative, so TalkBack reads only the sentence, and until the sentence exists it reads nothing here.
 */
@Composable
internal fun PredictionEndNotice(sentence: String?) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("detailPredictionEnd").semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("🌫️", Modifier.clearAndSetSemantics {})
        if (sentence != null) Text(sentence)
    }
}

/**
 * The notice's sentence, "Slackwater can't predict beyond this point". It is not in the iOS string catalog yet
 * (openwatersio/slackwater-ios#976), and Android takes its strings only from there, so the row shows the emoji alone
 * until the entry lands and this reads its resource.
 */
internal val predictionEndSentence: String?
    @Composable get() = null
