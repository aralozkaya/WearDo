package org.aralozkaya.weardo.feature.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight

data class WatchRadioOption<T>(
    val value: T,
    val label: String,
    val testTag: String,
    val key: String = label,
)

@Composable
fun <T> WatchOptionListScreen(
    title: String,
    options: List<WatchRadioOption<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    screenTestTag: String,
    listTestTag: String? = null,
    modifier: Modifier = Modifier,
    headerAction: (@Composable (Modifier, SurfaceTransformation) -> Unit)? = null,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        modifier = modifier
            .fillMaxSize()
            .testTag(screenTestTag),
        scrollIndicator = { ScrollIndicator(state = listState) },
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = rememberWatchListContentPadding(contentPadding, hasEdgeButton = false),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxSize()
                .then(if (listTestTag != null) Modifier.testTag(listTestTag) else Modifier),
        ) {
            item(key = "option_list_header", contentType = "header") {
                ListHeader(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                    transformation = SurfaceTransformation(transformationSpec),
                    modifier = Modifier.transformedHeight(this, transformationSpec),
                ) {
                    Text(
                        text = title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (headerAction != null) {
                item(key = "option_action") {
                    headerAction(Modifier.fillMaxWidth().transformedHeight(this, transformationSpec), SurfaceTransformation(transformationSpec))
                }
            }
            items(options, key = { "option_item_${it.key}" }, contentType = { "radio_option" }) { option ->
                RadioButton(
                    selected = selectedValue == option.value,
                    onSelect = { onSelect(option.value) },
                    transformation = SurfaceTransformation(transformationSpec),
                    label = {
                        Text(
                            text = option.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .testTag(option.testTag),
                )
            }
        }
    }
}
