package com.csbench.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.csbench.app.bench.Format
import com.csbench.app.ui.theme.csColors

/** 分组卡片：实色分组底色、16dp 圆角（DESIGN.md「统一主题」）。 */
@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val c = csColors()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(c.groupBg, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

/** 关键读数：22sp 半粗体 + 辅助说明。 */
@Composable
fun KeyReading(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    valueColor: Color? = null,
) {
    val c = csColors()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            value,
            style = MaterialTheme.typography.headlineMedium.copy(
                fontFeatureSettings = "tnum",
                color = valueColor ?: c.textPrimary,
            ),
        )
        Text(label, style = MaterialTheme.typography.bodyMedium.copy(color = c.textSecondary))
    }
}

/** 标签-数值行（正文 17sp / 辅助 14sp）。 */
@Composable
fun RowKV(label: String, value: String, valueWeight: Boolean = false) {
    val c = csColors()
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium.copy(color = c.textSecondary))
        Text(
            value,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontFeatureSettings = "tnum",
                color = if (valueWeight) c.textPrimary else c.textSecondary,
                fontWeight = if (valueWeight) FontWeight.SemiBold else FontWeight.Normal,
            ),
        )
    }
}

/** 实心主按钮：强调色背景 + 分组底色文字。 */
@Composable
fun PrimaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val c = csColors()
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 52.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = c.accent,
            contentColor = c.groupBg,
        ),
    ) { Text(text, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold)) }
}

@Composable
fun SecondaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val c = csColors()
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 52.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = c.accent,
        ),
    ) { Text(text, style = MaterialTheme.typography.bodyLarge) }
}

/** 危险/警示操作（停止测试）。 */
@Composable
fun WarnTextButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = csColors()
    TextButton(onClick = onClick, modifier = modifier.heightIn(min = 48.dp)) {
        Text(text, color = c.warn, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * 每秒速率折线：直线连接、无平滑插值，停顿落到零。
 * 可比较节点共用刻度：maxY 由调用方按结果集统一给出。
 * 图表带文字摘要（无障碍）。
 */
@Composable
fun SpeedSparkline(
    perSecond: List<Long>,
    maxY: Long,
    modifier: Modifier = Modifier,
    lineColor: Color? = null,
    accent: Boolean = false,
    slots: Int = perSecond.size,
) {
    val c = csColors()
    val color = lineColor ?: (if (accent) c.accent else c.textPrimary)
    val summary = if (perSecond.isEmpty()) "暂无每秒数据" else {
        val peak = perSecond.max()
        "每秒速率图，共 ${perSecond.size} 秒，峰值 ${Format.speed(peak.toDouble(), false)}，停顿秒数 ${perSecond.count { it == 0L }}"
    }
    Canvas(
        modifier = modifier
            .height(36.dp)
            .semantics { contentDescription = summary },
    ) {
        if (perSecond.isEmpty() || maxY <= 0) return@Canvas
        val n = perSecond.size
        val stepX = size.width / slots.coerceAtLeast(n)
        var x0 = 0.5f * stepX
        var y0 = (1f - (perSecond[0].toFloat() / maxY)).coerceIn(0f, 1f) * size.height
        if (n == 1) drawCircle(color, 3.dp.toPx(), Offset(x0, y0.coerceIn(3.dp.toPx(), size.height - 3.dp.toPx())))
        for (i in 1 until n) {
            val x1 = (i + 0.5f).coerceAtMost(n.toFloat()) * stepX
            val y1 = (1f - (perSecond[i].toFloat() / maxY)).coerceIn(0f, 1f) * size.height
            drawLine(
                color = color,
                start = Offset(x0, y0),
                end = Offset(x1, y1),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            x0 = x1
            y0 = y1
        }
        perSecond.forEachIndexed { i, value ->
            if (value == 0L) drawCircle(c.warn, 3.dp.toPx(), Offset((i + 0.5f) * stepX, size.height - 3.dp.toPx()))
        }
    }
}

/** 小圆点状态标记。 */
@Composable
fun Dot(color: Color, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Box(
        modifier
            .width(8.dp)
            .height(8.dp)
            .background(color, RoundedCornerShape(4.dp)),
    )
}
