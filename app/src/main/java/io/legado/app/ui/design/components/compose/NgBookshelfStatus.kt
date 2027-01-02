package io.legado.app.ui.design.components.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.ui.design.theme.NgTheme
import io.legado.app.R
import io.legado.app.lib.theme.accentColor
import io.legado.app.utils.ColorUtils

/**
 * 等效复刻书架旧 BadgeView 的尺寸、圆角、色值与零值隐藏行为。
 */
@Composable
fun NgBookshelfUnreadBadge(
    count: Int,
    highlight: Boolean,
    modifier: Modifier = Modifier,
) {
    if (count == 0) return

    val context = LocalContext.current
    // 番茄书架角标：浅灰底 #E6E7EA + #B2000000 字、圆角 2dp；有新章节时仍用主题强调色
    val containerColorInt = if (highlight) {
        context.accentColor
    } else {
        0xFFE6E7EA.toInt()
    }
    val contentColor = if (highlight) {
        if (ColorUtils.isColorLight(containerColorInt)) Color.Black else Color.White
    } else {
        Color(0xB2000000)
    }
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
            .background(
                color = Color(containerColorInt),
                shape = RoundedCornerShape(2.dp),
            )
            .padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = count.toString(),
            color = contentColor,
            textAlign = TextAlign.Center,
            maxLines = 1,
            style = TextStyle(
                fontFamily = NgTheme.fontFamily,
                fontSize = 10.5.sp,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
        )
    }
}

