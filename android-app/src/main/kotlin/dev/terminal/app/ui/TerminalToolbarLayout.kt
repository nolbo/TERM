package dev.terminal.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.ParentDataModifier
import androidx.compose.ui.unit.Density

/** The toolbar reports its terminal inset during measurement, including consumed system insets. */
internal class ToolbarContentInset(val height: (Int) -> Int) : ParentDataModifier {
    override fun Density.modifyParentData(parentData: Any?): Any = this@ToolbarContentInset
}

/** Place terminal content followed by its toolbar, allowing expansion to cover the terminal. */
@Composable
internal fun TerminalToolbarLayout(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val toolbarMeasurable = measurables[1]
        val toolbar = toolbarMeasurable.measure(constraints.copy(minHeight = 0))
        val inset = (toolbarMeasurable.parentData as? ToolbarContentInset)?.height?.invoke(toolbar.height)
            ?: toolbar.height
        val terminalHeight = (constraints.maxHeight - inset).coerceIn(0, constraints.maxHeight)
        val terminal = measurables[0].measure(constraints.copy(minHeight = terminalHeight, maxHeight = terminalHeight))
        layout(constraints.maxWidth, constraints.maxHeight) {
            terminal.placeRelative(0, 0)
            // Keep the toolbar's full bounds for drawing and input above the terminal.
            toolbar.placeRelative(0, constraints.maxHeight - toolbar.height)
        }
    }
}
