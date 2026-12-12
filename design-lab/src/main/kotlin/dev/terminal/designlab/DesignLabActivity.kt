package dev.terminal.designlab

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp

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
 * Stock M3 NavigationBar and items. Only the surface is TERM's: it floats on a rounded,
 * shadowed background instead of spanning the screen edge.
 */
@Composable
private fun CellNavBar(selected: Section, onSelect: (Section) -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.navigationBarsPadding().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
            .shadow(3.dp, RoundedCornerShape(28.dp)).clip(RoundedCornerShape(28.dp)),
    ) {
        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, windowInsets = WindowInsets(0, 0, 0, 0)) {
            Section.entries.forEach { s ->
                NavigationBarItem(
                    selected = s == selected, onClick = { onSelect(s) },
                    icon = { Icon(painterResource(s.icon), contentDescription = null) },
                    label = { Text(s.label) },
                )
            }
        }
    }
}
