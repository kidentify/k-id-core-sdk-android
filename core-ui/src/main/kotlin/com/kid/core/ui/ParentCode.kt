package com.kid.core.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.kid.core.KIDResult
import com.kid.core.ParentCode
import io.nayuki.qrcodegen.QrCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant

private const val QR_QUIET_ZONE = 4

/** The QR code's dark modules for [url], row by row, with no quiet zone. */
internal fun qrModules(url: String): List<BooleanArray> {
    val qr = QrCode.encodeText(url, QrCode.Ecc.MEDIUM)
    return List(qr.size) { y -> BooleanArray(qr.size) { x -> qr.getModule(x, y) } }
}

@Composable
private fun QrCodeImage(url: String, label: String) {
    val modules = remember(url) { qrModules(url) }
    // Dark on light in every theme: scanners expect it.
    Canvas(
        Modifier
            .size(192.dp)
            .background(Color.White)
            .semantics {
                contentDescription = label
                role = Role.Image
            },
    ) {
        val unit = size.width / (modules.size + QR_QUIET_ZONE * 2)
        modules.forEachIndexed { y, row ->
            row.forEachIndexed { x, dark ->
                if (dark) {
                    drawRect(Color.Black, Offset((x + QR_QUIET_ZONE) * unit, (y + QR_QUIET_ZONE) * unit), Size(unit, unit))
                }
            }
        }
    }
}

/** Where a successful code refresh sends focus: to the new code when it was still on the refresh button. */
internal enum class RefreshedCodeFocus {
    FOCUS,
    ANNOUNCE,
    ;

    companion object {
        fun after(focusOnButton: Boolean): RefreshedCodeFocus = if (focusOnButton) FOCUS else ANNOUNCE
    }
}

@Composable
internal fun ParentCodeCard(parentCode: ParentCode, refresh: suspend () -> KIDResult, modifier: Modifier = Modifier) {
    val core = requireCore()
    val a = core.appearance
    val t = core.strings.askAnAdult
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var buttonFocused by remember { mutableStateOf(false) }
    var afterRefresh by remember { mutableStateOf<RefreshedCodeFocus?>(null) }
    val codeFocus = remember { FocusRequester() }
    val expired by produceState(parentCode.expiresAt?.let { !Instant.now().isBefore(it) } ?: false, parentCode.expiresAt) {
        val expiresAt = parentCode.expiresAt
        if (expiresAt == null) {
            value = false
            return@produceState
        }
        val remaining = Duration.between(Instant.now(), expiresAt).toMillis()
        value = remaining <= 0
        if (remaining > 0) {
            delay(remaining)
            value = true
        }
    }
    // The expired view stays up until the refresh answers, so the button keeps its focus meanwhile.
    val showExpired = expired || busy
    val codeText = "${t.codeLabel}: ${parentCode.code}"
    KIDElement(a, ElementName.CARD, ElementName.ASK_AN_ADULT, modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            KIDElement(a, ElementName.TITLE) { KIDText(t.codeTitle) }
            if (showExpired) {
                KIDElement(a, ElementName.MUTED) { KIDText(t.codeExpiredDescription) }
                KIDButton(
                    if (busy) t.refreshingCode else t.refreshCode,
                    enabled = true,
                    onClick = {
                        if (busy) return@KIDButton
                        scope.launch {
                            busy = true
                            failed = false
                            val ok = refresh().ok
                            if (ok) afterRefresh = RefreshedCodeFocus.after(buttonFocused)
                            failed = !ok
                            busy = false
                        }
                    },
                    modifier = Modifier.onFocusChanged { buttonFocused = it.isFocused },
                )
                if (failed) KIDAlert(a, t.refreshCodeError)
            } else {
                KIDElement(a, ElementName.MUTED) { KIDText(t.codeDescription) }
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    QrCodeImage(parentCode.url, t.qrCodeScreenReaderLabel)
                }
                KIDElement(a, ElementName.MUTED) { KIDText(format(t.codeWebsite, mapOf("website" to parentCode.website))) }
            }
            // A new code appearing in this region is announced wherever focus is.
            Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                if (!showExpired) {
                    ParentCodeText(
                        parentCode.code,
                        codeText,
                        a.variables,
                        Modifier.focusRequester(codeFocus).focusable(),
                    )
                    LaunchedEffect(afterRefresh) {
                        if (afterRefresh == RefreshedCodeFocus.FOCUS) codeFocus.requestFocus()
                        afterRefresh = null
                    }
                }
            }
        }
    }
}

private const val CODE_SIZE = 32

/** The code, large and spaced like the VPC widget's, read out as [label] ("Code: K7M4XP"). */
@Composable
private fun ParentCodeText(code: String, label: String, v: AppearanceVariables, modifier: Modifier = Modifier) {
    BasicText(
        code,
        modifier.fillMaxWidth().semantics { contentDescription = label },
        style = TextStyle(
            fontSize = CODE_SIZE.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.2.em,
            color = v.colorPrimary,
            fontFamily = v.fontFamily,
            textAlign = TextAlign.Center,
        ),
    )
}

@Composable
internal fun OrDivider() {
    val core = requireCore()
    val line = Modifier.height(1.dp).background(core.appearance.variables.colorBorder)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(line.weight(1f))
        KIDElement(core.appearance, ElementName.MUTED) { KIDText(core.strings.askAnAdult.or, Modifier.padding(horizontal = 12.dp)) }
        Box(line.weight(1f))
    }
}
