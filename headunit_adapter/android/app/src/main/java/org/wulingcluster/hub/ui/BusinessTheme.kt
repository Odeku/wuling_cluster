package org.wulingcluster.hub.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 简约商务车规配色规范：低饱和深墨灰 + 铂金银 + 商务靛蓝 */
object BizColors {
    val Bg = Color(0xFF0E1117)
    val Rail = Color(0xFF131820)
    val Card = Color(0xFF171D27)
    val CardSub = Color(0xFF1D2532)
    val Border = Color(0xFF273142)
    val TextPrimary = Color(0xFFEEF2F7)
    val TextSecondary = Color(0xFFADBBCD)
    val Accent = Color(0xFF71E1CC)
    val AccentSoft = Color(0x2271E1CC)
    val Ok = Color(0xFF1A9E74)
    val OkSoft = Color(0x281A9E74)
    val Warn = Color(0xFFD4882A)
    val WarnSoft = Color(0x28D4882A)
    val Danger = Color(0xFFCE4347)
    val DangerSoft = Color(0x28CE4347)
}

private val BizDarkScheme = darkColorScheme(
    primary = BizColors.Accent,
    onPrimary = Color(0xFF092725),
    background = BizColors.Bg,
    surface = BizColors.Card,
    onBackground = BizColors.TextPrimary,
    onSurface = BizColors.TextPrimary,
    outline = BizColors.Border,
)

@Composable
fun BusinessClusterTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = BizDarkScheme, content = content)
}

@Composable
fun BizCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier,
        color = BizColors.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, BizColors.Border),
        content = content,
    )
}

@Composable
fun BizPill(
    text: String,
    fg: Color = BizColors.TextSecondary,
    bg: Color = BizColors.CardSub,
    border: Color = BizColors.Border,
) {
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
        )
    }
}

@Composable
fun BizPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = BizColors.Accent,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = if (containerColor == BizColors.Accent) Color(0xFF092725) else Color.White,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(text = text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun BizOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (active) BizColors.Accent else BizColors.Border),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (active) BizColors.AccentSoft else Color.Transparent,
            contentColor = if (active) Color.White else BizColors.TextSecondary,
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Text(text = text, fontSize = 13.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
    }
}
