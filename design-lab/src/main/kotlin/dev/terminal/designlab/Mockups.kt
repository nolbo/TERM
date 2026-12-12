package dev.terminal.designlab

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private enum class Mock(val label: String, val note: String) {
    Launch("실행", "하나의 spring 제스처. 셀이 팁에서 바깥으로 겹치며 제자리에서 점→셀로 자라 저절로 이어지고, 밑줄은 앞 끝이 달려 나가 선으로 그려진다. 화면을 탭하면 다시 재생."),
    Empty("빈 화면", "열린 세션이 없으면 프롬프트는 끊기고 커서는 점이 된다. 배경에는 Ambient wash만. 새 세션을 누르면 셀이 이어지고 커서가 선으로 늘어나며 연결을 시작한다."),
    Terminal("터미널", "커서는 셀이다. 명령이 실행되는 동안 점으로 접히고, 탭의 상태는 LinkIndicator와 ReadyIndicator로. 캔버스를 탭해 실행을 흉내 낸다."),
    Install("설치", "단계는 CellSteps, 바이트 진행은 단색 CellProgress. 설치가 진행 중이라는 상태는 카드 배경의 옅은 Signal이 말하고, 끝나면 중립으로 돌아간다."),
    Settings("설정", "기존 설정 골격(큰 제목, 28dp 그룹)을 유지한다. 선택은 tonal 채우기와 체크, 실행 중인 환경만 행 배경에 상태 그라데이션을 얻는다."),
}

@Composable
fun MockupsPage() {
    var mock by remember { mutableStateOf(Mock.Terminal) }
    LabPage("앱 시안", "TERM Cell을 실제 화면 구조에 적용한 시안. 제품 앱의 화면 구성과 컴포넌트 위치는 그대로 두었다.") {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Mock.entries.forEach { m ->
                val selected = m == mock
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp))
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer)
                        .clickable { mock = m }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CellBox(if (selected) 1f else 0f, 10.dp, if (selected) TermColors.StatusBlue else MaterialTheme.colorScheme.outline)
                    Text(m.label, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Text(mock.note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp))
        PhoneFrame {
            when (mock) {
                Mock.Launch -> LaunchMock()
                Mock.Empty -> EmptyMock()
                Mock.Terminal -> TerminalMock()
                Mock.Install -> InstallMock()
                Mock.Settings -> SettingsMock()
            }
        }
    }
}

@Composable
private fun PhoneFrame(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.width(312.dp).aspectRatio(9f / 18f).clip(RoundedCornerShape(40.dp))
                .border(6.dp, MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(40.dp))
                .padding(6.dp).clip(RoundedCornerShape(34.dp)).background(MaterialTheme.colorScheme.background),
        ) {
            content()
            // Status bar strip.
            Row(Modifier.fillMaxWidth().padding(top = 8.dp).height(24.dp).padding(horizontal = 30.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("9:41", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                Box(Modifier.size(width = 18.dp, height = 9.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.onSurface))
            }
        }
    }
}

@Composable
private fun Ico(id: Int, tint: Color = MaterialTheme.colorScheme.onSurface, size: Dp = 22.dp) =
    Icon(painterResource(id), contentDescription = null, tint = tint, modifier = Modifier.size(size))

// ---------------------------------------------------------------- 실행

@Composable
private fun LaunchMock() {
    var replay by remember { mutableIntStateOf(0) }
    val word = remember { Animatable(0f) }
    LaunchedEffect(replay) { word.snapTo(0f); delay(560); word.animateTo(1f, spring(dampingRatio = 1f, stiffness = 200f)) }
    Box(Modifier.fillMaxSize().background(TermColors.IconBackground).drawBehind { drawRect(ambientWash(size, alpha = 0.06f)) }
        .clickable { replay++ }, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(28.dp)) {
            LaunchMark(Modifier.width(150.dp).aspectRatio(TermCell.GlyphWidth / TermCell.GlyphHeight), replay)
            Text("TERM", style = MaterialTheme.typography.headlineMedium.copy(letterSpacing = 6.sp, fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = word.value),
                modifier = Modifier.graphicsLayer { translationY = (1f - word.value) * 8.dp.toPx() })
        }
    }
}

// ---------------------------------------------------------------- 세션 영역 (공통)

@Composable
private fun SessionArea(tabs: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 36.dp, start = 12.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
            PromptMark(Modifier.size(22.dp))
        }
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { tabs() }
        Row(
            Modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 10.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Ico(R.drawable.ic_material_symbol_layers_24, size = 20.dp)
            Ico(R.drawable.ic_material_symbol_settings_24, size = 20.dp)
        }
    }
}

@Composable
private fun SessionTab(title: String, selected: Boolean, link: LinkState, busy: Boolean = false) {
    Row(
        Modifier.clip(RoundedCornerShape(50))
            .background(if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
            .padding(start = 10.dp, end = 12.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LinkIndicator(link, size = 16.dp)
        Text(title, style = MaterialTheme.typography.labelLarge,
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
        if (selected) ReadyIndicator(busy, height = 6.dp)
    }
}

// ---------------------------------------------------------------- 빈 화면

@Composable
private fun EmptyMock() {
    var connecting by remember { mutableStateOf(false) }
    val link by animateFloatAsState(if (connecting) 1f else 0f, if (connecting) TermMotion.link() else TermMotion.breakApart(), label = "link")
    val transition = rememberInfiniteTransition(label = "empty")
    val breathe by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(2400, easing = LinearEasing)), label = "breathe")
    LaunchedEffect(connecting) { if (connecting) { delay(2600); connecting = false } }
    Box(Modifier.fillMaxSize().drawBehind { drawRect(ambientWash(size)) }) {
        SessionArea {}
        Column(Modifier.align(Alignment.Center).padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val seamPulse = 0.55f + 0.45f * kotlin.math.sin(breathe * 2 * Math.PI).toFloat()
            PromptMark(Modifier.width(120.dp).aspectRatio(1.3f), GlyphState(link = link, barCap = link, barExtent = link),
                seamColor = TermColors.StatusBlue.copy(alpha = if (connecting) 1f else seamPulse))
            Spacer(Modifier.height(8.dp))
            Text(if (connecting) "연결하는 중" else "열린 세션이 없습니다", style = MaterialTheme.typography.headlineSmall)
            Text("새 세션을 열어 실행환경에 연결하세요.", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            if (connecting) CellLoadingIndicator(size = 40.dp)
            else PromptButton(onClick = { connecting = true }) {
                Ico(R.drawable.ic_material_symbol_add_24, MaterialTheme.colorScheme.onPrimary)
                Text("새 세션")
            }
        }
    }
}

// ---------------------------------------------------------------- 터미널

@Composable
private fun TerminalMock() {
    var busy by remember { mutableStateOf(false) }
    var ctrl by remember { mutableStateOf(true) }
    LaunchedEffect(busy) { if (busy) { delay(2400); busy = false } }
    val mono = LocalMonoFamily.current
    val term = TextStyle(fontFamily = mono, fontSize = 12.sp, lineHeight = 18.sp, color = Color(0xFFD8DADF))
    val dim = Color(0xFF7E848C); val blue = TermColors.StatusBlue; val green = Color(0xFF8BD5A6)
    Column(Modifier.fillMaxSize().background(Color(0xFF0B0C0E))) {
        SessionArea {
            SessionTab("zsh", true, LinkState.Connected, busy)
            SessionTab("debian", false, LinkState.Connecting)
            SessionTab("ssh prod", false, LinkState.Disconnected)
        }
        Column(Modifier.weight(1f).fillMaxWidth().clickable { busy = true }.padding(horizontal = 14.dp, vertical = 14.dp)) {
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = blue)) { append("~/src/term") }; withStyle(SpanStyle(color = dim)) { append(" on ") }
                withStyle(SpanStyle(color = green)) { append("dev\n") }
                append("❯ ./gradlew :design-lab:assembleDebug\n")
                withStyle(SpanStyle(color = dim)) { append("> Task :design-lab:compileDebugKotlin\n") }
                withStyle(SpanStyle(color = green)) { append("BUILD SUCCESSFUL") }; append(" in 41s\n\n")
                withStyle(SpanStyle(color = blue)) { append("~/src/term") }; withStyle(SpanStyle(color = dim)) { append(" on ") }
                withStyle(SpanStyle(color = green)) { append("dev\n") }
            }, style = term)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (busy) "❯ ls -la build/outputs" else "❯ ", style = term)
                CellCursor(busy, Modifier.padding(start = 1.dp))
            }
        }
        // Extra keys: cells of 40dp height use the 0.2 ratio (8dp corners).
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(width = 32.dp, height = 4.dp).clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.outlineVariant))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("ESC", "TAB", "CTRL", "ALT").forEach { k ->
                    KeyCap(k, Modifier.weight(1f), active = k == "CTRL" && ctrl) { if (k == "CTRL") ctrl = !ctrl }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("~", "/", "|", "←", "↓", "↑", "→").forEach { k -> KeyCap(k, Modifier.weight(1f)) {} }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

/** The terminal cursor is a cell; while a command runs it collapses into a dot. */
@Composable
private fun CellCursor(busy: Boolean, modifier: Modifier = Modifier) {
    val bloom by animateFloatAsState(if (busy) 0f else 1f, if (busy) TermMotion.collapse() else TermMotion.bloom(), label = "cursor")
    val transition = rememberInfiniteTransition(label = "blink")
    val phase by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "phase")
    val color = if (busy) TermColors.StatusBlue else Color(0xFFD8DADF)
    Canvas(modifier.size(width = 8.dp, height = 16.dp)) {
        val w = size.width; val h = size.height
        // Corner invariance: the radius stays at half the dot, so only the edges retract.
        val dot = w * 0.75f
        val cw = lerp(dot, w, bloom); val ch = lerp(dot, h, bloom)
        val alpha = if (busy) 0.6f + 0.4f * kotlin.math.sin(phase * 2 * Math.PI).toFloat() else if (phase < 0.6f) 1f else 0.15f
        drawRoundRect(color.copy(alpha = alpha), Offset((w - cw) / 2f, (h - ch) / 2f), Size(cw, ch), CornerRadius(dot / 2f))
    }
}

@Composable
private fun KeyCap(label: String, modifier: Modifier, active: Boolean = false, onClick: () -> Unit) {
    val container by animateColorAsState(
        if (active) TermColors.StatusBlueContainer else MaterialTheme.colorScheme.surfaceContainerHigh, TermMotion.tint(), label = "key",
    )
    Box(
        modifier.height(40.dp).clip(RoundedCornerShape(8.dp)).background(container).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium.copy(fontFamily = LocalMonoFamily.current),
            color = if (active) Color(0xFFD7E3FF) else MaterialTheme.colorScheme.onSurface)
    }
}

// ---------------------------------------------------------------- 설치

@Composable
private fun InstallMock() {
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (true) {
            progress = 0f; delay(600)
            while (progress < 1f) { delay(140); progress = (progress + 0.013f).coerceAtMost(1f) }
            delay(2200)
        }
    }
    val steps = listOf("다운로드", "검증", "압축 해제", "구성")
    val step = when { progress < 0.55f -> 0; progress < 0.65f -> 1; progress < 0.9f -> 2; progress < 1f -> 3; else -> 4 }
    Column(Modifier.fillMaxSize().padding(top = 36.dp)) {
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                Ico(R.drawable.ic_material_symbol_arrow_back_24)
            }
        }
        Text("Debian 13 설치", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 16.dp))
        Column(
            Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                .stateWash(if (step >= 4) SurfaceState.Idle else SurfaceState.Active).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                    Ico(R.drawable.ic_material_symbol_dns_24)
                }
                Column(Modifier.weight(1f)) {
                    Text("Debian 13 (trixie)", style = MaterialTheme.typography.titleMedium)
                    Text("Userspace Linux · arm64", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                LinkIndicator(if (step >= 4) LinkState.Connected else LinkState.Connecting, size = 22.dp)
            }
            CellSteps(steps.size, step, Modifier.fillMaxWidth(), labels = steps, node = 12.dp)
            Text(if (step >= 4) "설치 완료" else "${steps[step]} 중", style = MaterialTheme.typography.titleSmall)
            CellProgress(progress, Modifier.fillMaxWidth())
            Row {
                Text("${(progress * 524).toInt()} MB / 524 MB", style = MaterialTheme.typography.bodySmall.copy(fontFamily = LocalMonoFamily.current),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Text("${(progress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall.copy(fontFamily = LocalMonoFamily.current))
            }
        }
        Column(
            Modifier.padding(12.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(14.dp),
        ) {
            val log = listOf("fetch rootfs.tar.zst", "sha256 ok", "extract 41,822 files", "configure locale, users").take(step.coerceAtMost(3) + 1)
            log.forEach { Text("› $it", style = TextStyle(fontFamily = LocalMonoFamily.current, fontSize = 11.sp, lineHeight = 16.sp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = {}, shapes = ButtonDefaults.shapes(), modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 28.dp)) {
            Text(if (step >= 4) "닫기" else "취소")
        }
    }
}

// ---------------------------------------------------------------- 설정

@Composable
private fun SettingsMock() {
    var selectedEnv by remember { mutableIntStateOf(0) }
    var haptics by remember { mutableStateOf(true) }
    var cursor by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().padding(top = 36.dp)) {
        Row(Modifier.padding(horizontal = 8.dp)) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                Ico(R.drawable.ic_material_symbol_arrow_back_24)
            }
        }
        Text("설정", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 12.dp))
        Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            GroupLabel("실행환경")
            listOf("Debian 13" to "Userspace Linux · 실행 중", "Alpine 3.22" to "Userspace Linux · 중지됨").forEachIndexed { i, (t, s) ->
                val shape = groupShape(i, 2)
                Row(
                    Modifier.fillMaxWidth().clip(shape)
                        .background(if (selectedEnv == i) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer)
                        .stateWash(if (i == 0) SurfaceState.Active else SurfaceState.Idle)
                        .clickable { selectedEnv = i }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    LinkIndicator(if (i == 0) LinkState.Connected else LinkState.Disconnected, size = 22.dp)
                    Column(Modifier.weight(1f)) {
                        Text(t, style = MaterialTheme.typography.titleMedium)
                        Text(s, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (selectedEnv == i) Ico(R.drawable.ic_material_symbol_check_24, TermColors.StatusBlue, 20.dp)
                }
            }
            Spacer(Modifier.height(12.dp))
            GroupLabel("터미널")
            SettingRow("글꼴", "Google Sans Code · 13sp", groupShape(0, 3))
            Column(Modifier.fillMaxWidth().clip(groupShape(1, 3)).background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("커서 모양", style = MaterialTheme.typography.titleMedium)
                val options = listOf("셀", "밑줄", "막대")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    options.forEachIndexed { i, o ->
                        SegmentedButton(selected = cursor == i, onClick = { cursor = i }, shape = SegmentedButtonDefaults.itemShape(i, options.size)) { Text(o) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().clip(groupShape(2, 3)).background(MaterialTheme.colorScheme.surfaceContainer)
                .clickable { haptics = !haptics }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("햅틱 피드백", style = MaterialTheme.typography.titleMedium)
                    Text("키 입력과 완료 동작", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(haptics, { haptics = it })
            }
        }
    }
}

private fun groupShape(index: Int, count: Int): RoundedCornerShape {
    val big = 24.dp; val small = 6.dp
    return RoundedCornerShape(
        topStart = if (index == 0) big else small, topEnd = if (index == 0) big else small,
        bottomStart = if (index == count - 1) big else small, bottomEnd = if (index == count - 1) big else small,
    )
}

@Composable
private fun GroupLabel(text: String) =
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 12.dp, bottom = 8.dp, top = 4.dp))

@Composable
private fun SettingRow(title: String, value: String, shape: RoundedCornerShape) {
    Column(Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
