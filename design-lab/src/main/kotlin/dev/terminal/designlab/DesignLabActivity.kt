package dev.terminal.designlab

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private enum class Section(val label: String, val icon: Int) {
    Overview("개요", R.drawable.ic_material_symbol_interests_24),
    Anatomy("해부", R.drawable.ic_material_symbol_tune_24),
    Motion("모션", R.drawable.ic_material_symbol_play_arrow_24),
    Color("색", R.drawable.ic_material_symbol_palette_24),
    Components("부품", R.drawable.ic_material_symbol_widgets_24),
    Mockups("시안", R.drawable.ic_material_symbol_terminal_24),
}

class DesignLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val initial = intent.getStringExtra("section")?.let { name -> Section.entries.firstOrNull { it.name.equals(name, true) } }
        setContent { LabTheme { DesignLab(initial ?: Section.Overview) } }
    }
}

@Composable
private fun DesignLab(initial: Section) {
    var section by rememberSaveable { androidx.compose.runtime.mutableStateOf(initial) }
    // Surface provides onSurface as LocalContentColor for every page and mockup.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Box(Modifier.fillMaxSize()) {
        AnimatedContent(section, transitionSpec = { fadeIn(TermMotion.tint()) togetherWith fadeOut(TermMotion.tint()) }, label = "section") { s ->
            when (s) {
                Section.Overview -> OverviewPage()
                Section.Anatomy -> AnatomyPage()
                Section.Motion -> MotionPage()
                Section.Color -> ColorPage()
                Section.Components -> ComponentsPage()
                Section.Mockups -> MockupsPage()
            }
        }
        CellNavBar(section, { section = it }, Modifier.align(Alignment.BottomCenter))
    } }
}

/**
 * Floating navigation whose indicator is a 32 x 52 dp cell (6.4 dp corners) built from the
 * line-dot primitive: on selection the leading end runs to the new tab first and the trailing end
 * follows, so the indicator briefly stretches into a line and settles as a cell in its new slot.
 */
@Composable
private fun CellNavBar(selected: Section, onSelect: (Section) -> Unit, modifier: Modifier = Modifier) {
    val itemWidth = 56.dp
    val indicatorWidth = 52.dp
    val index = selected.ordinal.toFloat()
    val start = remember { Animatable(index) }
    val end = remember { Animatable(index) }
    LaunchedEffect(selected) {
        val movingRight = index > start.value
        val lead = spring<Float>(dampingRatio = 0.8f, stiffness = 700f)
        val trail = spring<Float>(dampingRatio = 0.9f, stiffness = 240f)
        launch { end.animateTo(index, if (movingRight) lead else trail) }
        launch { start.animateTo(index, if (movingRight) trail else lead) }
    }
    val indicator = MaterialTheme.colorScheme.secondaryContainer
    Box(
        modifier.navigationBarsPadding().padding(bottom = 12.dp)
            .shadow(3.dp, RoundedCornerShape(50))
            .clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 6.dp, vertical = 6.dp),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val w = itemWidth.toPx(); val inset = (itemWidth - indicatorWidth).toPx() / 2f
            val left = start.value * w + inset
            val right = end.value * w + w - inset
            val h = 32.dp.toPx()
            drawRoundRect(indicator, Offset(left, 4.dp.toPx()), Size(right - left, h), CornerRadius(TermCell.Corner * h))
        }
        Row {
            Section.entries.forEach { s ->
                val isSelected = s == selected
                Column(
                    Modifier.width(itemWidth)
                        .clickable(remember { MutableInteractionSource() }, indication = null) { onSelect(s) }
                        .semantics { this.selected = isSelected; role = Role.Tab }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.size(width = indicatorWidth, height = 32.dp), contentAlignment = Alignment.Center) {
                        Icon(painterResource(s.icon), contentDescription = null, modifier = Modifier.size(22.dp),
                            tint = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(s.label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.height(18.dp).padding(top = 2.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
