package dev.terminal.designlab

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.fillMaxHeight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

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

private val Hidden = -TermCell.Dot / (1f - TermCell.Dot)

/**
 * The launch: one compact, spring-driven gesture (about 650 ms) instead of a timeline.
 * Every prompt cell grows from nothing through a dot into a cell in its own slot, radiating from
 * the tip; joints form by themselves as corners overlap. The cursor's trailing end appears with
 * them while its leading end travels out, so the underscore is drawn as a line, not revealed.
 */
@Composable
fun LaunchMark(modifier: Modifier, replayKey: Int) {
    val cells = remember { List(5) { Animatable(Hidden) } }
    val cap = remember { Animatable(Hidden) }
    val extent = remember { Animatable(0f) }
    val scale = remember { Animatable(0.9f) }
    LaunchedEffect(replayKey) {
        cells.forEach { it.snapTo(Hidden) }; cap.snapTo(Hidden); extent.snapTo(0f); scale.snapTo(0.9f)
        delay(200)
        val grow = spring<Float>(dampingRatio = 0.7f, stiffness = 260f)
        launch { scale.animateTo(1f, spring(dampingRatio = 0.85f, stiffness = 180f)) }
        cells.forEachIndexed { i, a -> launch { delay(abs(i - 2) * 35L); a.animateTo(1f, grow) } }
        launch { delay(60); cap.animateTo(1f, grow) }
        launch { delay(95); extent.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = 200f)) }
    }
    Canvas(modifier) {
        val layout = glyphLayout()
        withTransform({ scale(scale.value, scale.value, center) }) {
            drawPromptGlyph(
                GlyphState(link = 1f, bloom = cells.map { it.value }, barCap = cap.value, barExtent = extent.value),
                TermGradient.Prompt.brush(layout.size, origin = layout.origin), layout,
            )
        }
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
                .clickable { replay++ },
            contentAlignment = Alignment.Center,
        ) {
            LaunchMark(Modifier.fillMaxWidth(0.62f).aspectRatio(TermCell.GlyphWidth / TermCell.GlyphHeight), replay)
            Text("탭하여 다시 재생", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp))
        }
        SectionLabel("네 가지 원칙")
        Principle("01", "셀", "모든 형태는 모서리 0.2c의 둥근 사각형 셀에서 시작한다. 아이콘의 셀과 터미널의 문자 셀은 같은 단위다.") {
            MonoMark(Modifier.size(56.dp), GlyphState(link = 0f, barExtent = 0f))
        }
        Principle("02", "이음과 끊김", "관계는 모서리로 말한다. 다가오는 두 모서리의 외곽이 점점 각지며 맞닿고, 겹치면 두 외곽에서 오목 곡선이 자라 0.1c로 이어진다. 끊길 때는 그 반대.") {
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
        Principle("04", "빛은 인상이 필요한 순간에만", "컴포넌트와 일반 화면은 단색을 지킨다. 그라데이션은 빛번짐의 형태로, 실행·완료처럼 인상을 남겨야 하는 순간의 화면 배경에만 쓴다.") {
            var active by remember { mutableStateOf(true) }
            LaunchedEffect(Unit) { while (true) { delay(1600); active = !active } }
            Box(Modifier.size(width = 40.dp, height = 64.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.background)
                .glowBackground(visible = active)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)))
        }
        SectionLabel("층위")
        SpecCard("세 개의 층", caption = "M3 Expressive를 대체하지 않고 그 위에 TERM만의 층을 얹는다.") {
            Layer("3", "화면 시안", "터미널 · 빈 화면 · 설치 · 설정 · 실행", MaterialTheme.colorScheme.surfaceContainerHighest)
            Layer("2", "TERM Cell", "TERM 색상표 · 셀 기하 토큰 · 셀 모션 · 상태 그래픽(로딩·연결·커서)", MaterialTheme.colorScheme.primaryContainer)
            Layer("1", "Material 3 Expressive", "색상 역할 · Google Sans 타입 · Shapes · MotionScheme.expressive() · 기본 컴포넌트", MaterialTheme.colorScheme.surfaceContainerHigh)
        }
    }
}

@Composable
private fun MonoMark(modifier: Modifier, state: GlyphState) {
    val c = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        val l = glyphLayout()
        drawPromptGlyph(state, Brush.linearGradient(listOf(c, c)), layout = l)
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
            Text(index, style = MaterialTheme.typography.labelMedium.copy(fontFamily = LocalMonoFamily.current), color = MaterialTheme.colorScheme.primary)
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
    var extent by remember { mutableFloatStateOf(1f) }
    var guides by remember { mutableStateOf(true) }
    LabPage("아이콘 해부", "art/app-icon.svg를 실측해 셀 단위(c)로 정규화했다. 모든 컴포넌트는 이 비율을 공유한다.") {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.2f).clip(RoundedCornerShape(28.dp)).background(TermColors.IconBackground)
                .clickable { guides = !guides },
        ) {
            PromptMark(Modifier.fillMaxWidth().aspectRatio(1.2f).padding(24.dp),
                GlyphState(link, List(5) { bloom }, barExtent = extent), gradient = TermGradient.Prompt, guides = guides && link > 0.98f && bloom > 0.98f && extent > 0.98f)
            Text(if (guides) "가이드 숨기기" else "가이드 보기", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp))
        }
        SpecCard("직접 움직여 보기", caption = "아이콘은 정지된 한 장면일 뿐이다. 같은 기하가 연결·단절·점·셀의 상태를 모두 표현한다.") {
            LabeledSlider("연결 (link)", link, { link = it })
            LabeledSlider("셀 ⇄ 점 (bloom)", bloom, { bloom = it })
            LabeledSlider("선 ⇄ 점 (bar extent)", extent, { extent = it })
            TextButton(onClick = { link = 1f; bloom = 1f; extent = 1f }, shapes = ButtonDefaults.shapes()) { Text("아이콘 상태로") }
        }
        SpecCard("실측값", caption = "SVG 108u 뷰포트 기준. 1c = 11.38u.") {
            TokenRow("셀", "1c · 11.38u", "둥근 사각형. 모든 단위의 원자")
            TokenRow("모서리 반경", "0.2c · 2.28u", "변하지 않는 값 — 점과 셀을 잇는 불변량")
            TokenRow("대각 피치", "0.9c · 10.24u", "이웃 셀의 시작점 간격")
            TokenRow("모서리 겹침", "0.1c · 1.14u", "피치가 1c보다 짧아 생기는 이음")
            TokenRow("오목 필렛", "0.1c · 1.14u", "이음의 안쪽 모서리를 부드럽게")
            TokenRow("점", "0.4c", "모서리 원 하나 = 2 × 반경")
            TokenRow("밑줄", "3c × 1c", "두 끝 셀의 위·아래 모서리 라인이 이어진 선")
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
            TokenRow("표면 테두리", "모서리 × 0.2", "TERM 표면·카드 테두리에 셀 비율 적용")
        }
    }
}

// ---------------------------------------------------------------- 모션

@Composable
fun MotionPage() {
    LabPage("모션", "M3 Expressive의 spring 토큰을 그대로 쓰되, 동작마다 의미 있는 이름을 붙였다.") {
        var linked by remember { mutableStateOf(true) }
        val link by animateFloatAsState(if (linked) 1f else 0f, if (linked) TermMotion.link() else TermMotion.breakApart(), label = "l")
        SpecCard("이음 · 끊김", caption = "두 모서리 사이에 아무것도 끼워 넣지 않는다. 다가오는 모서리의 외곽이 점점 각져 맞닿고, 겹치기 시작하면 두 외곽에서 오목 곡선이 자라 이어진다. 끊어질 때는 곡선이 거둬지고 모서리가 다시 둥글어진다.") {
            Box(Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(20.dp)).background(TermColors.IconBackground).clickable { linked = !linked }) {
                PromptMark(Modifier.fillMaxWidth().height(180.dp).padding(20.dp), GlyphState(link = link, barExtent = link))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { linked = !linked }, shapes = ButtonDefaults.shapes()) { Text(if (linked) "끊기" else "잇기") }
            }
            TokenRow("link", "spring 0.8 / 380", "M3 default spatial")
            TokenRow("break", "spring 0.6 / 800", "M3 fast spatial")
        }

        var launchKey by remember { mutableIntStateOf(0) }
        SpecCard("실행", caption = "단계로 나눈 타임라인이 아니라 하나의 spring 제스처(약 650ms). 셀은 팁에서 바깥으로 35ms씩 겹치며 제자리에서 점→셀로 자라고, 모서리가 겹치는 순간 저절로 이어진다. 밑줄은 뒤 끝이 나타나는 동안 앞 끝이 달려 나가 선으로 그려진다.") {
            Box(Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(20.dp)).background(TermColors.IconBackground)
                .clickable { launchKey++ }, contentAlignment = Alignment.Center) {
                LaunchMark(Modifier.width(150.dp).aspectRatio(TermCell.GlyphWidth / TermCell.GlyphHeight), launchKey)
            }
            FilledTonalButton(onClick = { launchKey++ }, shapes = ButtonDefaults.shapes()) { Text("다시 재생") }
            TokenRow("cell", "spring 0.7 / 260", "팁 → 바깥, 35ms 겹침")
            TokenRow("cursor lead", "spring 0.78 / 200", "뒤 끝 등장 후 60ms → 앞 끝 출발 95ms")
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

        var right by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        SpecCard("선 ⇄ 점", caption = "선은 두 셀(뒤 끝·앞 끝)의 위·아래 모서리 라인이 이어진 것이다. 움직일 때 앞 끝이 먼저 출발하고 뒤 끝이 늦게 따라와 그 사이가 선으로 늘어나며, 둘이 다시 만나면 하나의 셀(점)이 된다. 모서리 반경은 변하지 않는다.") {
            Box(Modifier.fillMaxWidth().height(88.dp).clip(RoundedCornerShape(20.dp)).background(TermColors.IconBackground)
                .clickable { right = !right }, contentAlignment = Alignment.Center) {
                SpanDemo(right)
            }
            Row(Modifier.fillMaxWidth().height(56.dp).clickable { busy = !busy }, verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center) {
                Text("❯ ", style = MaterialTheme.typography.headlineSmall.copy(fontFamily = LocalMonoFamily.current))
                ReadyIndicator(busy, height = 18.dp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { right = !right }, shapes = ButtonDefaults.shapes()) { Text("이동") }
                FilledTonalButton(onClick = { busy = !busy }, shapes = ButtonDefaults.shapes()) { Text(if (busy) "완료" else "실행") }
            }
            TokenRow("lead", "spring 0.8 / 700", "앞 끝: 먼저, 빠르게")
            TokenRow("trail", "spring 0.9 / 240", "뒤 끝: 늦게, 부드럽게")
            TokenRow("keyframed", "M3 emphasized", "반복 모션(로딩·실행 중)은 cubic(0.2, 0, 0, 1)")
        }

        SpecCard("로딩", caption = "로고를 재사용하지 않는다. 0.9c 간격 2×2 자리에서 한 대각선의 두 점이 사각형으로 자라며 모서리가 이어지고, 그 쌍이 이음을 풀며 점을 거쳐 사라지는 동시에 다른 대각선이 자라 이어진다. 쉬는 점은 그리지 않는다. M3 LoadingIndicator와 같은 크기로 교체할 수 있다.") {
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
            Rule("선형 보간을 쓰지 않는다. 일회성 동작은 spring, 반복 동작은 M3 emphasized 곡선.")
            Rule("한 동작은 한 제스처다. 연쇄가 필요하면 35ms씩 겹쳐 하나의 움직임으로 읽히게 한다.")
            Rule("시스템 애니메이션 배율과 '애니메이션 줄이기'를 따른다. 꺼지면 최종 상태로 즉시 이동한다.")
        }
    }
}

/** One cell moving between two slots: the leading end leaves first, the trailing end follows. */
@Composable
private fun SpanDemo(right: Boolean) {
    val lead = remember { Animatable(0f) }
    val trail = remember { Animatable(0f) }
    LaunchedEffect(right) {
        val target = if (right) 4f else 0f
        launch { lead.animateTo(target, spring(dampingRatio = 0.8f, stiffness = 700f)) }
        launch { trail.animateTo(target, spring(dampingRatio = 0.9f, stiffness = 240f)) }
    }
    val color = MaterialTheme.colorScheme.onSurface
    val track = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.width(200.dp).height(40.dp)) {
        val unit = size.height
        val origin = Offset((size.width - 5f * unit) / 2f, 0f)
        listOf(0f, 4f).forEach { x -> drawCircle(track, TermCell.Dot / 2f * unit, origin + Offset((x + 0.5f) * unit, unit / 2f)) }
        val cp = CellPath(unit, origin)
        cp.span(trail.value, lead.value, 0f, 1f)
        drawPath(cp.path, color)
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
        val color = when (good) { true -> LocalTermSemantic.current.success; false -> MaterialTheme.colorScheme.error; null -> MaterialTheme.colorScheme.primary }
        Box(Modifier.padding(top = 7.dp).size(7.dp).clip(RoundedCornerShape(50)).background(color))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------------------------------------------------------------- 색 · 그라데이션

@Composable
fun ColorPage() {
    LabPage("색", "파란색 primary의 TERM 색상표. 다크와 라이트 모두에서 채도를 지키고, 대비는 톤 간격으로 확보한다. 오른쪽 위 버튼으로 테마를 바꿔 볼 수 있다.") {
        PaletteSections()
        SectionLabel("그라데이션 — 빛번짐")
        GlowSections()
        SpecCard("채널 배지", caption = "배지 칩은 단색이고, 그라데이션은 채널 마크에만 있다. 채널 고유 색조의 채도를 높이되(40~56) 두 정지점은 같은 계열로 색조 12°·톤 12 차이만 둬 화려하지 않게 했다.") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Channel.entries.forEach { ChannelBadge(it) }
            }
        }
        SectionLabel("브랜드 마크")
        GradientToken(TermGradient.Prompt)
        SpecCard("빛번짐 규칙", caption = "TERM의 그라데이션은 색의 혼합이 아니라 빛이다.") {
            Rule("하나의 연속된 빛이다. 안쪽 밝기·헤일로·프린지·그레인은 경계 있는 층이 아니라 촘촘히 섞인 함수로 그린다.")
            Rule("모든 색은 하나의 메인 키에서 나온다. 프린지는 메인 색조의 이웃(−22°)이라 어떤 메인 색과도 어우러진다.")
            Rule("직선 보간·단단한 가장자리를 쓰지 않는다. 감쇠는 exp(−3x²)로 끝이 보이지 않게 사라진다.")
            Rule("광원은 시작 위 모서리의 빛 하나다. 그 모서리 가까이에만 머물고 화면 하단과 한가운데에는 빛이 없다.")
            Rule("빛은 프롬프트의 흐름(135°)을 따라 1.45배 길게 번진다.")
            Rule("인상을 남겨야 하는 순간에만: 실행 화면, 설치·업데이트 완료, 첫 실행. 일반 화면·카드·진행 중·오류·빈 화면에는 쓰지 않는다.")
            Rule("로고에는 빛번짐을 쓰지 않는다. 컴포넌트와 텍스트에도 쓰지 않는다.")
            Rule("빛은 그 순간이 올 때 한 번, 천천히 떠오른다. 반복하거나 반짝이지(shimmer) 않는다.")
        }
        SpecCard("좋은 예 · 나쁜 예") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                DoDont(Modifier.weight(1f), true, "실행·완료 같은 순간에만") {
                    Column(Modifier.fillMaxWidth().glowBackground().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.fillMaxWidth(0.7f).height(10.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest))
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { 0.5f }, modifier = Modifier.fillMaxWidth())
                        Box(Modifier.fillMaxWidth().height(28.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.primary))
                    }
                }
                DoDont(Modifier.weight(1f), false, "일반 카드·화면에 깔기") {
                    val dark = LocalTermDark.current
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        repeat(2) {
                            Box(Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .drawBehind { drawGlowField(GlowLights.Brand, dark) })
                        }
                        LinearProgressIndicator(progress = { 0.5f }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
fun SingleChoiceRow(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, o ->
            SegmentedButton(
                selected = selected == i, onClick = { onSelect(i) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
            ) { Text(o) }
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
        SpecCard("아이콘", caption = "TERM이 직접 그린 아이콘. 24 그리드, 1.5 선, 둥근 끝·둥근 꺾임. 곡률은 세 단계(몸체 3 · 꺾임 2 · 작은 부속 1.25)로 통일하고, 읽히는 최소한의 선만 남긴다. 붙어 있는 부분은 잇고 간격은 실제로 분리된 요소 사이에만 두며, 화살 몸통은 화살촉의 둥근 꼭짓점에 정확히 맞물린다. tools/icons/generate_term_icons.py에서 생성한다.") {
            val context = androidx.compose.ui.platform.LocalContext.current
            val names = listOf("add", "remove", "close", "check", "check_circle", "chevron_right", "expand_more", "chevron_line_down", "arrow_back", "more_vert", "delete", "download", "content_copy", "save", "play_arrow", "stop", "refresh", "search", "settings", "layers", "team_dashboard", "deployed_code", "terminal", "science", "memory", "lan", "code", "visibility", "visibility_off", "undo", "monitoring", "link", "language", "folder_data", "filter_alt", "edit", "block", "app_info", "terminal_single", "terminal_split", "toolbar_drag", "toolbar_edit", "toolbar_remove")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                names.forEach { name ->
                    val id = context.resources.getIdentifier("ic_term_$name", "drawable", context.packageName)
                    Column(Modifier.width(72.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center) {
                            Icon(painterResource(id), contentDescription = name, modifier = Modifier.size(36.dp))
                        }
                        Icon(painterResource(id), contentDescription = null, modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(name, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        SpecCard("아이콘 라이브러리", caption = "프로필·워크스페이스에서 고를 수 있는 아이콘과 런타임 마크(Android · Userspace Linux · Debian · Ubuntu · Arch)도 같은 규칙으로 다시 그렸다. 브랜드 마크는 원본 로고를 옮기지 않고 그 브랜드를 알아보게 하는 형태 하나만 남겨 TERM 선으로 그린다.") {
            val ui = remember { setOf("add", "remove", "close", "check", "check_circle", "chevron_right", "expand_more", "chevron_line_down", "arrow_back", "more_vert", "delete", "download", "content_copy", "save", "play_arrow", "stop", "refresh", "search", "settings", "layers", "team_dashboard", "deployed_code", "terminal", "science", "memory", "lan", "code", "visibility", "visibility_off", "undo", "monitoring", "link", "language", "folder_data", "filter_alt", "edit", "block", "app_info", "terminal_single", "terminal_split", "toolbar_drag", "toolbar_edit", "toolbar_remove") }
            val library = remember {
                R.drawable::class.java.fields.map { it.name to it.getInt(null) }
                    .filter { (n, _) -> n.startsWith("ic_term_") && n.removePrefix("ic_term_") !in ui }
                    .sortedWith(compareBy({ !it.first.startsWith("ic_term_runtime_") }, { it.first }))
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                library.forEach { (field, id) ->
                    val name = field.removePrefix("ic_term_")
                    Column(Modifier.width(60.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Box(Modifier.size(52.dp).clip(RoundedCornerShape(13.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center) {
                            Icon(painterResource(id), contentDescription = name, modifier = Modifier.size(32.dp))
                        }
                        Text(name.removePrefix("runtime_"), style = MaterialTheme.typography.labelSmall, maxLines = 1,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        SpecCard("M3 컴포넌트 그대로", caption = "버튼·진행 막대·스위치·칩은 M3 Expressive 기본 컴포넌트를 형태와 동작 그대로 쓴다. TERM이 더하는 것은 컴포넌트가 놓이는 배경과 테두리뿐이다.") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {}, shapes = ButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_term_add), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp)); Text("새 세션")
                }
                FilledTonalButton(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("Tonal") }
                OutlinedButton(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("Outlined") }
            }
            var p by remember { mutableFloatStateOf(0.42f) }
            val animated by animateFloatAsState(p, TermMotion.link(), label = "progress")
            LinearProgressIndicator(progress = { animated }, modifier = Modifier.fillMaxWidth())
            Slider(p, { p = it })
            var on by remember { mutableStateOf(true) }
            var chip by remember { mutableIntStateOf(0) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Native", "Rootless", "AVF").forEachIndexed { i, label ->
                    FilterChip(selected = chip == i, onClick = { chip = i }, label = { Text(label) })
                }
                Spacer(Modifier.weight(1f))
                Switch(on, { on = it })
            }
        }
        SpecCard("배경과 테두리", caption = "같은 M3 컴포넌트를 TERM 표면에 올린 예. 표면은 단색 tonal 배경과 단색 테두리뿐이며 그라데이션은 쓰지 않는다. 컴포넌트 자체는 바뀌지 않는다.") {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp)).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Debian 13 설치 중", style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(progress = { 0.46f }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("취소") }
            }
        }
        SpecCard("LinkIndicator", caption = "세션·실행환경·SSH 연결 상태. 두 셀 사이에는 아무것도 없다. 끊김은 떨어진 둥근 셀(회색), 연결 중은 모서리가 각져 닿기 직전까지 다가오기를 반복(파랑), 연결됨은 아이콘처럼 이어진 셀(파랑).") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                LinkState.entries.forEach { s ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LinkIndicator(s, size = 40.dp)
                        Text(s.label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        SpecCard("ReadyIndicator", caption = "입력 대기는 밑줄(선), 실행 중에는 두 끝이 만나 셀 하나가 선의 길이를 오가며 늘었다 맺힌다. 탭 제목이나 알림 옆에 12dp로.") {
            var busy by remember { mutableStateOf(true) }
            Row(Modifier.clickable { busy = !busy }.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("debian", style = MaterialTheme.typography.titleMedium)
                ReadyIndicator(busy)
                Text(if (busy) "실행 중" else "입력 대기", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        SpecCard("CellLoadingIndicator", caption = "로고와 무관한 로딩. 아이콘과 같은 0.9c 간격의 2×2 자리에서 한 대각선의 두 점이 사각형으로 자라 모서리가 이어지고, 이음이 풀리며 사라지는 동시에 다른 대각선이 자라 이어진다. 쉬는 점은 보이지 않는다.") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                CellLoadingIndicator(size = 24.dp); CellLoadingIndicator(size = 32.dp); CellLoadingIndicator(size = 48.dp)
                CellLoadingIndicator(size = 48.dp, color = MaterialTheme.colorScheme.tertiary)
            }
        }
        SpecCard("상태 표면", caption = "행은 단색이다. 선택은 M3 tonal 채우기와 체크, 상태는 LinkIndicator와 설명 문구가 말한다.") {
            var selected by remember { mutableIntStateOf(0) }
            listOf(
                Triple("Debian 13", "Userspace Linux · 패키지 업데이트 중", SurfaceState.Active),
                Triple("Alpine 3.22", "Userspace Linux · 시작 실패", SurfaceState.Error),
                Triple("Android", "Native 셸 · 대기", SurfaceState.Idle),
            ).forEachIndexed { i, (t, s, state) ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                        .background(if (selected == i) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
                        .clickable { selected = i }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    LinkIndicator(when (state) { SurfaceState.Active -> LinkState.Connected; SurfaceState.Error -> LinkState.Disconnected; else -> LinkState.Disconnected }, size = 24.dp)
                    Column(Modifier.weight(1f)) {
                        Text(t, style = MaterialTheme.typography.titleMedium)
                        Text(s, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (selected == i) Icon(painterResource(R.drawable.ic_term_check), null, Modifier.size(20.dp))
                }
            }
        }
        SpecCard("내비게이션", caption = "하단 바는 M3 NavigationBar 그대로다. 떠 있는 둥근 배경과 그림자만 TERM 표면 규칙을 따른다.") {
            Text("이 앱의 하단 바가 실제 예시다.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---------------------------------------------------------------- 색상표

@Composable
private fun PaletteSections() {
    val cs = MaterialTheme.colorScheme
    val dark = LocalTermDark.current
    SpecCard("키 컬러", caption = "모든 역할은 키의 색조·채도를 고정한 채 톤만 바꿔 뽑는다(HCT). 중립도 무채색이 아니라 primary 색조를 띤다.") {
        TermKeys.Core.plus(TermKeys.Extended).forEach { key ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(7.dp)).background(key.tone(if (dark) 72 else 40)))
                Column(Modifier.weight(1f)) {
                    Text(key.name, style = MaterialTheme.typography.titleSmall)
                    Text("hue %.0f · chroma %.0f".format(key.hue, key.chroma), style = MaterialTheme.typography.bodySmall.copy(fontFamily = LocalMonoFamily.current),
                        color = cs.onSurfaceVariant)
                }
            }
        }
    }
    SpecCard("톤 팔레트", caption = "0에서 100까지. 같은 키에서 톤만 다르므로 어느 톤에서도 색조가 흐트러지지 않는다.") {
        Row(Modifier.fillMaxWidth().padding(start = 64.dp)) {
            TermKeys.Tones.forEach { t ->
                Text("$t", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall.copy(fontFamily = LocalMonoFamily.current, fontSize = 8.sp),
                    color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
        TermKeys.Core.plus(TermKeys.Extended).forEach { key ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (key == TermKeys.NeutralVariant) "N. var" else key.name, Modifier.width(64.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                Row(Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(6.dp))) {
                    TermKeys.Tones.forEach { t -> Box(Modifier.weight(1f).fillMaxHeight().background(key.tone(t))) }
                }
            }
        }
    }
    SpecCard("채도를 지키는 톤 선택", caption = "sRGB에서 파랑은 톤 80 부근에서 채도가 약 35로 막히고, 톤 90에서는 약 20까지 떨어진다. 관례 톤 대신 채도가 남는 톤을 고르고, 대비는 on 색의 톤을 더 멀리 두어 확보했다.") {
        ChromaCompare("다크 primary", "M3 관례 톤 80", TermKeys.Primary.tone(80), "TERM 톤 72", TermDarkScheme.primary)
        ChromaCompare("라이트 primaryContainer", "M3 관례 톤 90", TermKeys.Primary.tone(90), "TERM 톤 80", TermLightScheme.primaryContainer)
        ChromaCompare("primary 역할", "기존 무채색", LegacyDarkColors.primary, "TERM 다크", TermDarkScheme.primary)
    }
    SpecCard("역할", caption = if (dark) "다크 테마의 역할 색과 on 색. 숫자는 WCAG 대비." else "라이트 테마의 역할 색과 on 색. 숫자는 WCAG 대비.") {
        RoleRow(listOf(Triple("primary", cs.primary, cs.onPrimary), Triple("container", cs.primaryContainer, cs.onPrimaryContainer)))
        RoleRow(listOf(Triple("secondary", cs.secondary, cs.onSecondary), Triple("container", cs.secondaryContainer, cs.onSecondaryContainer)))
        RoleRow(listOf(Triple("tertiary", cs.tertiary, cs.onTertiary), Triple("container", cs.tertiaryContainer, cs.onTertiaryContainer)))
        RoleRow(listOf(Triple("error", cs.error, cs.onError), Triple("container", cs.errorContainer, cs.onErrorContainer)))
        val sem = LocalTermSemantic.current
        RoleRow(listOf(Triple("success", sem.success, sem.onSuccess), Triple("warning", sem.warning, sem.onWarning)))
        RoleRow(listOf(Triple("surface", cs.surface, cs.onSurface), Triple("container", cs.surfaceContainer, cs.onSurface),
            Triple("high", cs.surfaceContainerHigh, cs.onSurface), Triple("highest", cs.surfaceContainerHighest, cs.onSurface)))
    }
    SpecCard("대비 검증", caption = "텍스트는 4.5:1(AA), 테두리 같은 비텍스트는 3:1 이상. 같은 표가 단위 테스트(TermPaletteTest)로 두 테마 모두에서 검증된다.") {
        TextRolePairs.forEach { pair ->
            val ratio = contrast(pair.fg(cs), pair.bg(cs))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(width = 34.dp, height = 22.dp).clip(RoundedCornerShape(5.dp)).background(pair.bg(cs)), contentAlignment = Alignment.Center) {
                    Text("Aa", style = MaterialTheme.typography.labelSmall, color = pair.fg(cs))
                }
                Text(pair.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                Text("%.1f".format(ratio), style = MaterialTheme.typography.labelMedium.copy(fontFamily = LocalMonoFamily.current))
                val grade = when { ratio >= 7 -> "AAA"; ratio >= pair.min -> if (pair.min < 4.5) "3:1" else "AA"; else -> "미달" }
                Text(grade, Modifier.width(34.dp), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.End,
                    color = if (ratio >= pair.min) cs.onSurfaceVariant else cs.error)
            }
        }
    }
    SpecCard("기존 무채색과 비교", caption = "같은 M3 컴포넌트를 세 색상표에 올렸다. 컴포넌트는 그대로이고 색상표만 다르다.") {
        SchemePreview("기존 (무채색 다크)", LegacyDarkColors)
        SchemePreview("TERM 다크", TermDarkScheme)
        SchemePreview("TERM 라이트", TermLightScheme)
    }
}

@Composable
private fun ChromaCompare(title: String, beforeLabel: String, before: Color, afterLabel: String, after: Color) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(Triple(beforeLabel, before, false), Triple(afterLabel, after, true)).forEach { (label, c, isAfter) ->
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(c)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)))
                    Column {
                        Text(label, style = MaterialTheme.typography.labelMedium, color = if (isAfter) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("chroma %.0f".format(chromaOf(c)), style = MaterialTheme.typography.labelSmall.copy(fontFamily = LocalMonoFamily.current),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun RoleRow(items: List<Triple<String, Color, Color>>) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { (name, bg, fg) ->
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(bg)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(10.dp)).padding(10.dp),
            ) {
                Text(name, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
                Text("%.1f:1".format(contrast(fg, bg)), style = MaterialTheme.typography.labelSmall.copy(fontFamily = LocalMonoFamily.current), color = fg)
            }
        }
    }
}

@Composable
private fun SchemePreview(label: String, scheme: androidx.compose.material3.ColorScheme) {
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(scheme.surface)
                .border(1.dp, scheme.outlineVariant, RoundedCornerShape(20.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("새 세션") }
                FilledTonalButton(onClick = {}, shapes = ButtonDefaults.shapes()) { Text("Tonal") }
                Spacer(Modifier.weight(1f))
                Switch(true, {})
            }
            LinearProgressIndicator(progress = { 0.6f }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = true, onClick = {}, label = { Text("Rootless") })
                FilterChip(selected = false, onClick = {}, label = { Text("AVF") })
            }
        }
    }
}

// ---------------------------------------------------------------- 빛번짐

@Composable
private fun GlowSections() {
    val dark = LocalTermDark.current
    val cs = MaterialTheme.colorScheme
    SpecCard("평범한 그라데이션과 비교", caption = "같은 파랑, 같은 최대 불투명도. 선형은 띠로, 일반 방사형은 원판으로 보이지만 빛번짐은 경계 없이 번지고 가장자리에서 이웃 색조로 흐른다.") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("선형", "방사형", "빛번짐").forEachIndexed { i, label ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(16.dp)).background(cs.background)
                        .border(1.dp, cs.outlineVariant, RoundedCornerShape(16.dp))
                        .drawBehind {
                            val key = GlowLights.Brand
                            when (i) {
                                0 -> drawRect(plainLinear(size, key, dark))
                                1 -> drawRect(plainRadial(size, key, dark))
                                else -> drawGlowField(key, dark)
                            }
                        })
                    Text(label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
    SpecCard("하나로 이어진 빛", caption = "안쪽 밝기·헤일로·프린지·그레인은 경계 있는 층이 아니라 촘촘히 섞인 함수다. 하나씩 꺼 보면 각자 맡은 일이 보이지만, 켜 두면 어디서 바뀌는지 보이지 않아야 한다.") {
        var lift by remember { mutableStateOf(true) }
        var halo by remember { mutableStateOf(true) }
        var fringe by remember { mutableStateOf(true) }
        var grain by remember { mutableStateOf(true) }
        val layers = GlowLayers(lift, halo, fringe, grain)
        Box(Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(20.dp)).background(cs.background)
            .border(1.dp, cs.outlineVariant, RoundedCornerShape(20.dp))
            .drawBehind {
                drawLight(Offset(size.width * 0.38f, size.height * 0.45f), size.maxDimension * 0.8f, GlowLights.Brand, dark, layers, scale = 1.5f)
                if (layers.grain) drawGrain(if (dark) 0.035f else 0.025f)
            })
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(lift, { lift = !lift }, label = { Text("안쪽 밝기") })
            FilterChip(halo, { halo = !halo }, label = { Text("헤일로") })
            FilterChip(fringe, { fringe = !fringe }, label = { Text("프린지") })
            FilterChip(grain, { grain = !grain }, label = { Text("그레인") })
        }
        TokenRow("안쪽 밝기", "톤 74", "같은 색조가 넓게 스며드는 밝기. 따로 보이는 점이 아니다")
        TokenRow("헤일로", "exp(−3x²)", "빛의 몸통. 가장자리 없는 가우시안 감쇠")
        TokenRow("프린지", "색조 −22°", "가장자리로 갈수록 메인 색의 이웃 색조로 흐름")
        TokenRow("그레인", "2.5~3.5%", "저불투명도 감쇠의 밴딩 제거")
    }
    SpecCard("프린지는 메인 색에서", caption = "프린지의 색은 고정값이 아니다. 메인 키의 색조를 이웃으로 옮겨 만들기 때문에, 메인 색이 바뀌면 함께 바뀌고 언제나 같은 계열로 어우러진다.") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("브랜드" to GlowLights.Brand, "완료" to GlowLights.Complete, "예: 따뜻한 키" to GlowLight(TermKeys.Warning.hue, 56.0, 0.32f)).forEach { (label, light) ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(16.dp)).background(cs.background)
                        .border(1.dp, cs.outlineVariant, RoundedCornerShape(16.dp))
                        .drawBehind { drawGlowField(light, dark) })
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(light.lift(dark), light.halo(dark), light.fringe(dark)).forEach { c ->
                            Box(Modifier.size(14.dp).clip(RoundedCornerShape(3.dp)).background(c))
                        }
                    }
                    Text(label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
    SpecCard("언제 쓰는가", caption = "빛번짐은 사용자에게 인상을 남겨야 하는 순간에만 켠다. 일상적인 화면과 카드는 단색이고, 진행 중이나 오류 같은 상태도 빛으로 표현하지 않는다.") {
        var done by remember { mutableStateOf(false) }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.background)
                .glowBackground(GlowLights.Complete, visible = done).border(1.dp, cs.outlineVariant, RoundedCornerShape(20.dp)).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(if (done) "Debian 13 준비 완료" else "Debian 13 설치 중", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(40.dp))
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(cs.surfaceContainerHigh).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(if (done) "완료 — 이 순간에만 빛이 천천히 떠오른다" else "진행 중 — 빛 없음", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                LinearProgressIndicator(progress = { if (done) 1f else 0.46f }, modifier = Modifier.fillMaxWidth())
            }
        }
        FilledTonalButton(onClick = { done = !done }, shapes = ButtonDefaults.shapes()) { Text(if (done) "다시 진행 중으로" else "완료하기") }
        Rule("쓴다: 실행 화면 · 설치/업데이트 완료 · 첫 실행 환영", true)
        Rule("쓰지 않는다: 일반 화면 · 카드 · 빈 화면 · 진행 중 · 오류 · 로고", false)
    }
}
