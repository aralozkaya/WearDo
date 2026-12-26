package org.aralozkaya.weardo.shared.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DisplayFormattersTest {

    @Test
    fun formatsAllEnumsWithoutRawUnderscores() {
        SyncMode.entries.forEach { mode ->
            assertThat(DisplayFormatters.formatSyncModeLabel(mode)).doesNotContain("_")
        }
        TaskStatus.entries.forEach { status ->
            assertThat(DisplayFormatters.formatTaskStatusLabel(status)).doesNotContain("_")
        }
        TaskSortOrder.entries.forEach { order ->
            assertThat(DisplayFormatters.formatSortOrderLabel(order)).doesNotContain("_")
        }
        ThemeMode.entries.forEach { mode ->
            assertThat(DisplayFormatters.formatThemeModeLabel(mode)).doesNotContain("_")
        }
        TileLayoutOption.entries.forEach { layout ->
            assertThat(DisplayFormatters.formatTileLayoutLabel(layout)).doesNotContain("_")
        }
        ComplicationOption.entries.forEach { option ->
            assertThat(DisplayFormatters.formatComplicationOptionLabel(option)).doesNotContain("_")
        }
        assertThat(DisplayFormatters.formatRecurrenceFrequencyLabel(null)).isEqualTo("None")
        RecurrenceFrequency.entries.forEach { freq ->
            assertThat(DisplayFormatters.formatRecurrenceFrequencyLabel(freq)).doesNotContain("_")
        }
    }

    @Test
    fun ellipsizeTextRespectsLimit() {
        assertThat(DisplayFormatters.ellipsizeText("Short", 10)).isEqualTo("Short")
        assertThat(DisplayFormatters.ellipsizeText("ExactTenCh", 10)).isEqualTo("ExactTenCh")
        assertThat(DisplayFormatters.ellipsizeText("LongerThanTen", 10)).isEqualTo("LongerTha…")
        assertThat(DisplayFormatters.ellipsizeText("Abc", 1)).isEqualTo("A…")
    }
}
