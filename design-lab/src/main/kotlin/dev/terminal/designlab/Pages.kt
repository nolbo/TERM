package dev.terminal.designlab

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.max

// ---------------------------------------------------------------- shared page scaffolding

@Composable
fun LabPage(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.verticalScroll(rememberScrollState()).statusBarsPadding()
            .padding(horizontal = 16.dp).padding(top = 24.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.displaySmall, modifier = Modifier.semantics { heading() })
            Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        content()
    }
}

@Composable
fun SpecCard(
    title: String,
    modifier: Modifier = Modifier,
    caption: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            if (caption != null) Text(caption, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        content()
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 12.dp, top = 8.dp).semantics { heading() },
    )
}

@Composable
fun TokenRow(name: String, value: String, note: String? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = LocalMonoFamily.current),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun LabeledSlider(label: String, value: Float, onChange: (Float) -> Unit, range: ClosedFloatingPointRange<Float> = 0f..1f) {
    Column {
        Row(Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Text("%.2f".format(value), style = MaterialTheme.typography.labelLarge.copy(fontFamily = LocalMonoFamily.current),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(value, onChange, valueRange = range)
    }
}

/**
 * The launch sequence. Every prompt cell stays in its own slot: a dot appears, then grows into
 * a cell; neighbours join by themselves the moment their corners overlap. The cursor follows as
 * a single dot stretching into the bar.
 */
fun launchState(t: Float): GlyphState {
    fun seg(a: Float, b: Float) = ((t - a) / (b - a)).coerceIn(0f, 1f)
    // Negative bloom shrinks a dot below 0.4c; at -0.67 it has not appeared yet.
    val hidden = -TermCell.Dot / (1f - TermCell.Dot)
    val bloom = List(5) { i ->
        val local = seg(0.04f + i * 0.075f, 0.50f + i * 0.075f)
        if (local < 0.28f) {
            // Appear: the dot scales in and settles (ease-out ends at rest, a natural beat).
            val a = local / 0.28f
            hidden * (1f - (1f - (1f - a) * (1f - a) * (1f - a)))
        } else {
            easeInOut((local - 0.28f) / 0.72f)
        }
    }
    return GlyphState(link = 1f, bloom = bloom, barReveal = seg(0.60f, 0.94f))
}

/** Plays [launchState] once per [replayKey]. */
@Composable
fun LaunchMark(modifier: Modifier, replayKey: Int, durationMillis: Int = 2600) {
    val anim = remember { Animatable(0f) }
    LaunchedEffect(replayKey) {
        anim.snapTo(0f); delay(250)
        anim.animateTo(1f, tween(durationMillis, easing = LinearEasing))
    }
    val t = anim.value
    Canvas(modifier) {
        val layout = glyphLayout()
        drawPromptGlyph(launchState(t), TermGradient.Prompt.brush(layout.size, origin = layout.origin), layout = layout)
    }
}

// ---------------------------------------------------------------- 개요

@Composable
fun OverviewPage() {
    var replay by remember { mutableIntStateOf(0) }
    LabPage("TERM Cell", "Material 3 Expressive 위에 쌓은 TERM의 디자인 언어 — 아이콘의 셀에서 출발한다.") {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.15f).clip(RoundedCornerShape(28.dp))
                .background(TermColors.IconBackground)
                .drawBehind { drawRect(ambientWash(size)) }
                .clickable { replay++ },
            contentAlignment = Alignment.Center,
        ) {
            LaunchMark(Modifier.fillMaxWidth(0.62f).aspectRatio(TermCell.GlyphWidth / TermCell.GlyphHeight), replay)
            Text("탭하여 다시 재생", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp))
        }
        SectionLabel("네 가지 원칙")
        Principle("01", "셀", "모든 형태는 모서리 0.2c의 둥근 사각형 셀에서 시작한다. 아이콘의 셀과 터미널의 문자 셀은 같은 단위다.") {
            MonoMark(Modifier.size(56.dp), GlyphState(link = 0f, barFuse = 0f))
        }
        Principle("02", "이음과 끊김", "관계는 모서리로 말한다. 연결은 두 셀의 모서리가 0.1c 겹치는 것, 단절은 그 이음매가 점으로 남는 것이다.") {
            var s by remember { mutableStateOf(LinkState.Connected) }
            LaunchedEffect(Unit) { while (true) { delay(1600); s = if (s == LinkState.Connected) LinkState.Disconnected else LinkState.Connected } }
            LinkIndicator(s, size = 48.dp)
        }
        Principle("03", "점 ⇄ 셀", "모서리는 변하지 않는다. 변이 걷히면 네 모서리가 만나 점이 되고, 변이 자라면 점은 다시 셀이 된다.") {
            var on by remember { mutableStateOf(true) }
            LaunchedEffect(Unit) { while (true) { delay(1300); on = !on } }
            val b by animateFloatAsState(if (on) 1f else 0f, if (on) TermMotion.bloom() else TermMotion.collapse(), label = "b")
            CellBox(b, 44.dp)
        }
        Principle("04", "색은 이음매에", "표면은 중립을 지킨다. 그라데이션은 연결·진행·주 동작이 만나는 접점에만, 화면당 한 번 나타난다.") {
            PromptMark(Modifier.size(56.dp), GlyphState(link = 0.35f))
        }
        SectionLabel("층위")
        SpecCard("세 개의 층", caption = "M3 Expressive를 대체하지 않고 그 위에 TERM만의 층을 얹는다.") {
            Layer("3", "화면 시안", "터미널 · 빈 화면 · 설치 · 설정 · 실행", MaterialTheme.colorScheme.surfaceContainerHighest)
            Layer("2", "TERM Cell", "셀 기하 토큰 · 그라데이션 어휘 · 셀 모션 · 셀 컴포넌트", TermColors.StatusBlueContainer)
            Layer("1", "Material 3 Expressive", "색상 역할 · Google Sans 타입 · Shapes · MotionScheme.expressive() · 기본 컴포넌트", MaterialTheme.colorScheme.surfaceContainerHigh)
        }
    }
}

@Composable
private fun MonoMark(modifier: Modifier, state: GlyphState) {
    val c = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        val l = glyphLayout()
        drawPromptGlyph(state, Brush.linearGradient(listOf(c, c)), layout = l, showSeams = false)
    }
}

@Composable
fun CellBox(bloom: Float, size: Dp, color: Color = MaterialTheme.colorScheme.onSurface) {
    Canvas(Modifier.size(size)) {
        val unit = this.size.minDimension
        val cp = CellPath(unit, Offset.Zero)
        cp.bloomCell(0f, 0f, bloom)
        drawPath(cp.path, color)
    }
}

@Composable
private fun Principle(index: String, title: String, body: String, visual: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(index, style = MaterialTheme.typography.labelMedium.copy(fontFamily = LocalMonoFamily.current), color = TermColors.StatusBlue)
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) { visual() }
    }
}

@Composable
private fun Layer(index: String, title: String, body: String, color: Color) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(color).padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(index, style = MaterialTheme.typography.titleMedium.copy(fontFamily = LocalMonoFamily.current))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---------------------------------------------------------------- 해부

@Composable
fun AnatomyPage() {
    var link by remember { mutableFloatStateOf(1f) }
    var bloom by remember { mutableFloatStateOf(1f) }
    var fuse by remember { mutableFloatStateOf(1f) }
    var barBloom by remember { mutableFloatStateOf(1f) }
    var guides by remember { mutableStateOf(true) }
    LabPage("아이콘 해부", "art/app-icon.svg를 실측해 셀 단위(c)로 정규화했다. 모든 컴포넌트는 이 비율을 공유한다.") {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.2f).clip(RoundedCornerShape(28.dp)).background(TermColors.IconBackground)
                .clickable { guides = !guides },
        ) {
            PromptMark(Modifier.fillMaxWidth().aspectRatio(1.2f).padding(24.dp),
                GlyphState(link, List(5) { bloom }, fuse, barBloom), guides = guides && link > 0.98f && bloom > 0.98f)
            Text(if (guides) "가이드 숨기기" else "가이드 보기", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp))
        }
        SpecCard("직접 움직여 보기", caption = "아이콘은 정지된 한 장면일 뿐이다. 같은 기하가 연결·단절·점·셀의 상태를 모두 표현한다.") {
            LabeledSlider("연결 (link)", link, { link = it })
            LabeledSlider("셀 ⇄ 점 (bloom)", bloom, { bloom = it })
            LabeledSlider("밑줄 융합 (fuse)", fuse, { fuse = it })
            LabeledSlider("커서 ⇄ 말줄임 (bar bloom)", barBloom, { barBloom = it })
            TextButton(onClick = { link = 1f; bloom = 1f; fuse = 1f; barBloom = 1f }, shapes = ButtonDefaults.shapes()) { Text("아이콘 상태로") }
        }
        SpecCard("실측값", caption = "SVG 108u 뷰포트 기준. 1c = 11.38u.") {
            TokenRow("셀", "1c · 11.38u", "둥근 사각형. 모든 단위의 원자")
            TokenRow("모서리 반경", "0.2c · 2.28u", "변하지 않는 값 — 점과 셀을 잇는 불변량")
            TokenRow("대각 피치", "0.9c · 10.24u", "이웃 셀의 시작점 간격")
            TokenRow("모서리 겹침", "0.1c · 1.14u", "피치가 1c보다 짧아 생기는 이음")
            TokenRow("오목 필렛", "0.1c · 1.14u", "이음의 안쪽 모서리를 부드럽게")
            TokenRow("점", "0.4c", "모서리 원 하나 = 2 × 반경")
            TokenRow("밑줄", "3c × 1c", "셀 세 개가 변으로 융합")
            TokenRow("글리프", "5.8c × 4.6c", "프롬프트 5셀 + 커서 3셀")
        }
        SpecCard("모서리 불변", caption = "셀이 점으로 줄어드는 동안 반경은 0.2c로 고정된다. 줄어드는 것은 변뿐이다.") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                listOf(1f, 0.75f, 0.5f, 0.25f, 0f).forEach { b -> CellBox(b, 48.dp) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("셀", "", "", "", "점").forEach { Text(it, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(48.dp)) }
            }
        }
        SpecCard("UI 단위로 옮기기", caption = "셀 크기를 정하면 나머지는 비율로 따라온다.") {
            TokenRow("셀 16dp", "모서리 3.2dp · 점 6.4dp", "진행·단계·상태 표시")
            TokenRow("셀 40dp", "모서리 8dp · 점 16dp", "extra key, 탭 아이콘")
            TokenRow("셀 32dp × 56dp", "모서리 6.4dp · 점 12.8dp", "내비게이션 인디케이터")
            TokenRow("눌린 버튼", "높이 × 0.2", "누르면 알약이 셀이 된다")
        }
    }
}

// ---------------------------------------------------------------- 모션

@Composable
fun MotionPage() {
    LabPage("모션", "M3 Expressive의 spring 토큰을 그대로 쓰되, 동작마다 의미 있는 이름을 붙였다.") {
        var linked by remember { mutableStateOf(true) }
        val link by animateFloatAsState(if (linked) 1f else 0f, if (linked) TermMotion.link() else TermMotion.breakApart(), label = "l")
        SpecCard("이음 · 끊김", caption = "끊어질 때 맞닿은 모서리는 다시 둥글어지고, 그 사이의 목은 점으로 떨어져 이음매에 남는다. 이어질 때는 점이 목으로 부풀어 두 모서리를 붙인다.") {
            Box(Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(20.dp)).background(TermColors.IconBackground).clickable { linked = !linked }) {
                PromptMark(Modifier.fillMaxWidth().height(180.dp).padding(20.dp), GlyphState(link = link))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { linked = !linked }, shapes = ButtonDefaults.shapes()) { Text(if (linked) "끊기" else "잇기") }
            }
            TokenRow("link", "spring 0.8 / 380", "M3 default spatial")
            TokenRow("break", "spring 0.6 / 800", "M3 fast spatial")
        }

        var bloomed by remember { mutableStateOf(true) }
        SpecCard("점 ⇄ 셀 (양방향)", caption = "Bloom: 점의 네 모서리가 갈라지며 변이 자라고 부드럽게 자리 잡는다(약 2% 안착). Collapse: 변이 걷히고 모서리가 만나 점에 무반동으로 내려앉는다. 반경은 끝까지 0.2c로 고정.") {
            Box(Modifier.fillMaxWidth().height(140.dp).clickable { bloomed = !bloomed }, contentAlignment = Alignment.Center) {
                CellGrid(bloomed)
            }
            FilledTonalButton(onClick = { bloomed = !bloomed }, shapes = ButtonDefaults.shapes()) { Text(if (bloomed) "점으로" else "셀로") }
            TokenRow("bloom", "spring 0.78 / 300")
            TokenRow("collapse", "spring 1.0 / 420")
            TokenRow("stagger", "${TermMotion.StaggerMillis}ms", "프롬프트 경로(위→팁→아래) 순서")
        }

        var busy by remember { mutableStateOf(false) }
        SpecCard("커서 ⇄ 말줄임", caption = "밑줄 커서는 셀 세 개가 융합된 것이다. 작업이 시작되면 셀로 갈라져 점 세 개(…)가 되고, 끝나면 다시 하나의 커서로 붙는다.") {
            Row(Modifier.fillMaxWidth().height(72.dp).clickable { busy = !busy }, verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center) {
                Text("❯ ", style = MaterialTheme.typography.headlineSmall.copy(fontFamily = LocalMonoFamily.current))
                ReadyIndicator(busy, height = 18.dp)
            }
            FilledTonalButton(onClick = { busy = !busy }, shapes = ButtonDefaults.shapes()) { Text(if (busy) "완료" else "실행") }
        }

        SpecCard("로딩", caption = "각 셀이 제자리에서 점으로 접혔다 피어나는 파동이 프롬프트를 따라 흐르고, 이음은 파동이 지날 때 풀렸다 다시 이어진다. 커서는 길이만 숨 쉬듯 변한다. M3 LoadingIndicator와 같은 크기로 교체할 수 있다.") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CellLoadingIndicator(size = 64.dp)
                    Text("TERM Cell", style = MaterialTheme.typography.labelMedium)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    M3Loading()
                    Text("M3 기본", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        SpecCard("모션 규칙") {
            Rule("상태가 바뀔 때만 움직인다. 로딩을 제외하면 대기 중 반복 애니메이션은 없다.")
            Rule("공간 이동은 spatial, 색·투명도는 effects spring. 새로운 물리를 만들지 않는다.")
            Rule("연쇄는 프롬프트 경로를 따른다: 위 셀 → 팁 → 아래 셀 → 커서.")
            Rule("시스템 애니메이션 배율과 '애니메이션 줄이기'를 따른다. 꺼지면 최종 상태로 즉시 이동한다.")
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun M3Loading() = LoadingIndicator(Modifier.size(64.dp))

@Composable
private fun CellGrid(bloomed: Boolean) {
    val cols = 7; val rows = 3
    val anims = List(cols * rows) { i ->
        val delayMs = ((i % cols) + (i / cols)) * TermMotion.StaggerMillis
        val target = if (bloomed) 1f else 0f
        val a = remember { Animatable(1f) }
        LaunchedEffect(bloomed) { delay(delayMs.toLong()); a.animateTo(target, if (bloomed) TermMotion.bloom() else TermMotion.collapse()) }
        a
    }
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.width(260.dp).height(110.dp)) {
        val unit = size.height / (rows + (rows - 1) * 0.3f)
        val cp = CellPath(unit, Offset((size.width - (cols + (cols - 1) * 0.3f) * unit) / 2f, 0f))
        for (i in 0 until cols * rows) cp.bloomCell((i % cols) * 1.3f, (i / cols) * 1.3f, anims[i].value)
        drawPath(cp.path, Brush.linearGradient(listOf(color, color)))
    }
}

@Composable
fun Rule(text: String, good: Boolean? = null) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        val color = when (good) { true -> TermColors.Aqua; false -> MaterialTheme.colorScheme.error; null -> TermColors.StatusBlue }
        Box(Modifier.padding(top = 7.dp).size(7.dp).clip(RoundedCornerShape(50)).background(color))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------------------------------------------------------------- 색 · 그라데이션

@Composable
fun ColorPage() {
    LabPage("색 · 그라데이션", "중립적인 차가운 다크 표면 위에서, 색은 의미가 있을 때만, 그라데이션은 접점에만 쓴다.") {
        SpecCard("기반 색상", caption = "제품의 명시적 다크 색상표를 그대로 쓴다. 파란색은 활성·준비·진행 상태 전용이다.") {
            val cs = MaterialTheme.colorScheme
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Swatch("surface", cs.surface); Swatch("container", cs.surfaceContainer); Swatch("high", cs.surfaceContainerHigh)
                Swatch("highest", cs.surfaceContainerHighest); Swatch("primary", cs.primary); Swatch("outline", cs.outline)
                Swatch("status", TermColors.StatusBlue); Swatch("glyph", TermColors.Glyph)
            }
        }
        SectionLabel("그라데이션 어휘")
        TermGradient.entries.forEach { g -> GradientToken(g) }
        SpecCard("그라데이션 규칙", caption = "절제가 개성을 만든다. 드물게 나타나야 나타날 때 의미가 있다.") {
            Rule("색은 이음매에: 연결 지점, 진행의 앞머리, 주 동작, 활성 모서리에만 쓴다.")
            Rule("방향은 프롬프트의 흐름을 따른다: 기본 135°(위·시작 → 아래·끝). 진행은 진행 방향.")
            Rule("화면당 한 번. 두 번째 강조가 필요하면 단색 tonal을 쓴다.")
            Rule("넓은 표면에는 Ambient wash만 허용하며 불투명도는 8%를 넘지 않는다.")
            Rule("본문 텍스트에 그라데이션을 쓰지 않는다. 그라데이션 위 텍스트는 모든 정지점에서 4.5:1 이상.")
            Rule("상태 변화와 함께만 움직인다. 대기 중 반짝임(shimmer)은 쓰지 않는다.")
        }
        SpecCard("좋은 예 · 나쁜 예") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                DoDont(Modifier.weight(1f), true, "주 동작 하나에만") {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest))
                        Box(Modifier.fillMaxWidth(0.7f).height(10.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest))
                        Spacer(Modifier.height(12.dp))
                        Box(Modifier.fillMaxWidth().height(28.dp).clip(RoundedCornerShape(50)).drawBehind { drawRect(TermGradient.Prompt.brush(size, 110f)) })
                    }
                }
                DoDont(Modifier.weight(1f), false, "배경 전체를 칠하기") {
                    Box(Modifier.fillMaxWidth().height(96.dp).drawBehind { drawRect(Brush.linearGradient(listOf(TermColors.Violet, TermColors.Rose, TermColors.Ember))) }) {
                        Text("Welcome", style = MaterialTheme.typography.titleMedium, color = Color.White, modifier = Modifier.align(Alignment.Center))
                    }
                }
            }
        }
        SpecCard("Ambient wash", caption = "빈 화면이나 실행 화면처럼 콘텐츠가 비어 있을 때만. 시작 모서리에서 번지는 상태 색, 최대 8%.") {
            Box(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.background)
                .drawBehind { drawRect(ambientWash(size)) }.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp)))
        }
        SpecCard("채널 배지", caption = "채널 아이콘의 색조만 남기고 채도를 낮춘, 밝기가 비슷한 두 정지점 그라데이션. 강조가 아니라 옅은 색감으로 읽힌다. 앱 정보·업데이트 화면에서만 쓴다.") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChannelBadge(TermGradient.Stable, "TERM")
                ChannelBadge(TermGradient.Preview, "Preview")
                ChannelBadge(TermGradient.Debug, "Debug · main")
                ChannelBadge(TermGradient.Dev, "Debug · dev")
            }
        }
    }
}

@Composable
private fun Swatch(name: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(11.dp)).background(color).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(11.dp)))
        Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun GradientToken(g: TermGradient) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(12.8.dp)).drawBehind { drawRect(g.brush(size)) })
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(g.label, style = MaterialTheme.typography.titleMedium)
            Text(g.role, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(g.stops.joinToString(" → ") { "#%06X".format(it.value.toLong().ushr(32).toInt() and 0xFFFFFF) },
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = LocalMonoFamily.current),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DoDont(modifier: Modifier, good: Boolean, label: String, content: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)) { content() }
        Rule((if (good) "좋음 · " else "피함 · ") + label, good)
    }
}

// ---------------------------------------------------------------- 컴포넌트

@Composable
fun ComponentsPage() {
    LabPage("컴포넌트", "M3 Expressive 컴포넌트는 그대로 쓰고, 셀 언어가 의미를 더하는 곳에만 TERM 컴포넌트를 둔다.") {
        SpecCard("버튼", caption = "PromptButton은 화면의 단 하나의 주 동작. 누르면 알약이 셀 모서리(0.2×높이)로 morph한다. 나머지는 M3 Expressive shapes 버튼.") {
            PromptButton(onClick = {}) {
                Icon(painterResource(R.drawable.ic_material_symbol_add_24), null)
                Text("새 세션")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("Filled") }
                FilledTonalButton(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("Tonal") }
                OutlinedButton(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("Outlined") }
            }
        }
        SpecCard("CellProgress", caption = "익숙한 둥근 막대 형태를 유지한다. 인디케이터는 점에서 시작해 알약으로 늘어나고, 트랙 끝의 정지 점이 목적지를 표시한다. Signal은 앞머리에만.") {
            var p by remember { mutableFloatStateOf(0.42f) }
            CellProgress(p, Modifier.fillMaxWidth())
            Slider(p, { p = it })
        }
        SpecCard("CellSteps", caption = "크기로 상태를 말한다: 지난 단계는 작은 셀, 현재 단계는 고요한 테두리를 두른 온전한 셀, 다음 단계는 점. 색은 중립 역할 안에 머문다.") {
            var step by remember { mutableIntStateOf(1) }
            CellSteps(5, step, Modifier.fillMaxWidth(), labels = listOf("준비", "다운로드", "검증", "압축 해제", "구성"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { step = max(0, step - 1) }, shapes = ButtonDefaults.shapes()) { Text("이전") }
                FilledTonalButton(onClick = { step = (step + 1).coerceAtMost(4) }, shapes = ButtonDefaults.shapes()) { Text("다음") }
            }
        }
        SpecCard("LinkIndicator", caption = "세션·실행환경·SSH 연결 상태. 프롬프트의 최소 단위인 두 셀과 이음매로 상태를 말한다.") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                LinkState.entries.forEach { s ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LinkIndicator(s, size = 40.dp)
                        Text(s.label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        SpecCard("ReadyIndicator", caption = "프롬프트 옆 상태: 입력 대기(커서) ⇄ 실행 중(말줄임). 탭 제목이나 알림 옆에 12dp로.") {
            var busy by remember { mutableStateOf(true) }
            Row(Modifier.clickable { busy = !busy }.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("debian", style = MaterialTheme.typography.titleMedium)
                ReadyIndicator(busy)
                Text(if (busy) "실행 중" else "입력 대기", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        SpecCard("CellLoadingIndicator") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                CellLoadingIndicator(size = 24.dp); CellLoadingIndicator(size = 32.dp); CellLoadingIndicator(size = 48.dp)
                CellLoadingIndicator(size = 48.dp, gradient = TermGradient.Signal)
            }
        }
        SpecCard("Corner seam 선택", caption = "선택된 표면은 시작 모서리에서 빛이 들어오는 얇은 획만 얻는다. 채우기는 tonal 그대로.") {
            var selected by remember { mutableIntStateOf(0) }
            listOf("Debian 13" to "Userspace Linux · arm64", "Alpine 3.22" to "Userspace Linux · 경량", "Android" to "Native 셸").forEachIndexed { i, (t, s) ->
                val a by animateFloatAsState(if (selected == i) 1f else 0f, TermMotion.tint(), label = "seam$i")
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                        .background(if (selected == i) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerHigh)
                        .cornerSeam(a, 20.dp).clickable { selected = i }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    LinkIndicator(if (selected == i) LinkState.Connected else LinkState.Disconnected, size = 24.dp)
                    Column(Modifier.weight(1f)) {
                        Text(t, style = MaterialTheme.typography.titleMedium)
                        Text(s, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        SpecCard("내비게이션 인디케이터", caption = "하단 바의 인디케이터는 32×56dp 셀(모서리 6.4dp). 선택이 바뀌면 이전 셀은 점으로 접히고 새 셀이 점에서 피어난다.") {
            Text("이 앱의 하단 바가 실제 동작 예시다.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
