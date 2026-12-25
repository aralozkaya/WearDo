package org.aralozkaya.weardocompanion.feature.widgets

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardo.shared.model.AppSettings
import org.aralozkaya.weardo.shared.model.SyncMode
import org.aralozkaya.weardo.shared.model.TaskStatus
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardocompanion.feature.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class PhoneWidgetsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun render(today: Boolean, mode: SyncMode = SyncMode.LOCAL_ONLY, height: Int = 250): View {
        val task = TodoTask("a", "a", "local", "Due today", due = Instant.now())
        val tasks = listOf(task, task.copy(id = "b", uid = "b", due = null),
            task.copy(id = "c", uid = "c", status = TaskStatus.COMPLETED))
        return WidgetSnapshot(tasks, AppSettings(useDynamicColor = false), mode)
            .views(context, today, height).apply(context, FrameLayout(context))
    }

    @Test
    fun filtersOpenRowsResizesAndRoutesActions() {
        assertThat(render(false).findViewById<LinearLayout>(R.id.widget_rows).childCount).isEqualTo(2)
        assertThat(render(false, height = 110).findViewById<LinearLayout>(R.id.widget_rows).childCount).isEqualTo(1)
        val today = render(true)
        assertThat(today.findViewById<LinearLayout>(R.id.widget_rows).childCount).isEqualTo(1)
        val title = today.findViewById<TextView>(R.id.widget_task)
        assertThat(title.text.toString()).isEqualTo("Due today")
        title.performClick()
        assertThat(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.identifier).isEqualTo("a")
        today.findViewById<View>(R.id.widget_add).performClick()
        assertThat(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.action).isEqualTo(PhoneWidgets.ADD)
    }

    @Test
    fun bridgeHidesTasksAndAddAction() {
        val view = render(false, SyncMode.DAVX5_PROVIDER)
        assertThat(view.findViewById<LinearLayout>(R.id.widget_rows).childCount).isEqualTo(0)
        assertThat(view.findViewById<View>(R.id.widget_add).visibility).isEqualTo(View.GONE)
        assertThat(view.findViewById<TextView>(R.id.widget_empty).text.toString())
            .isEqualTo(context.getString(R.string.widget_bridge))
    }
}
