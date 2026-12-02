package dev.voltra.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Font size in sp that follows the user's font scale up to [maxScale] and stays put beyond it.
 * Used for hero numbers that sit inside fixed-size shapes and would otherwise overflow them.
 */
internal fun Density.cappedFontSize(base: TextUnit, maxScale: Float): TextUnit {
    val cap = (base.value * maxScale).dp
    // Android scales large and small text differently. Cap the rendered dp, then invert the
    // same conversion so the requested size still uses the user's current font settings.
    return if (base.toDp() <= cap) base else cap.toSp()
}

data class MetricItem(
    val title: String,
    val value: String,
    val hint: String,
)

@Composable
fun Panel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(24.dp))
            .padding(20.dp),
        content = content,
    )
}

@Composable
fun SectionLabel(
    value: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = value,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.4.sp,
        modifier = modifier,
    )
}

/**
 * Heading with a quiet caption. The caption sits at the end of the same line when both texts fit
 * whole; otherwise it moves under the heading. Neither text is ever truncated: large font or a long
 * translation wraps instead.
 */
@Composable
fun SectionTitle(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val stackedGap = with(density) { 2.dp.roundToPx() }
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            Text(
                text = title,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = subtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
            )
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val titleMeasurable = measurables[0]
        val subtitleMeasurable = measurables[1]
        val titleWide = titleMeasurable.maxIntrinsicWidth(Constraints.Infinity)
        val subtitleWide = subtitleMeasurable.maxIntrinsicWidth(Constraints.Infinity)
        if (titleWide + gap + subtitleWide <= width) {
            val titlePlaceable = titleMeasurable.measure(Constraints(maxWidth = titleWide))
            val subtitlePlaceable = subtitleMeasurable.measure(Constraints(maxWidth = subtitleWide))
            val height = maxOf(titlePlaceable.height, subtitlePlaceable.height)
            layout(width, height) {
                titlePlaceable.placeRelative(0, height - titlePlaceable.height)
                subtitlePlaceable.placeRelative(width - subtitlePlaceable.width, height - subtitlePlaceable.height)
            }
        } else {
            val titlePlaceable = titleMeasurable.measure(Constraints(maxWidth = width))
            val subtitlePlaceable = subtitleMeasurable.measure(Constraints(maxWidth = width))
            layout(width, titlePlaceable.height + stackedGap + subtitlePlaceable.height) {
                titlePlaceable.placeRelative(0, 0)
                subtitlePlaceable.placeRelative(0, titlePlaceable.height + stackedGap)
            }
        }
    }
}

@Composable
fun MetricCard(
    title: String,
    value: String,
    hint: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(22.dp))
            .heightIn(min = 112.dp)
            .padding(16.dp)
            .semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = hint,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A row of [MetricCard]s that are all as tall as the tallest one, even when a value wraps. */
@Composable
fun MetricRow(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
fun MetricGrid(
    items: List<MetricItem>,
    columns: Int,
    modifier: Modifier = Modifier,
) {
    val safeColumns = columns.coerceAtLeast(1)
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items.chunked(safeColumns).forEach { rowItems ->
            MetricRow {
                rowItems.forEach { item ->
                    MetricCard(
                        title = item.title,
                        value = item.value,
                        hint = item.hint,
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(safeColumns - rowItems.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun NoteText(
    value: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = value,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        modifier = modifier.padding(horizontal = 4.dp),
    )
}

@Composable
fun DetailLine(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}
