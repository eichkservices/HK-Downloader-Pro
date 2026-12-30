package com.example.apexdownloader.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.apexdownloader.theme.AccentCyan
import com.example.apexdownloader.theme.AccentGreen
import com.example.apexdownloader.theme.AccentOrange
import com.example.apexdownloader.theme.AccentOrangeLight
import com.example.apexdownloader.theme.AccentViolet
import com.example.apexdownloader.theme.TextPrimary
import com.example.apexdownloader.theme.TextSecondary
import com.example.apexdownloader.theme.TextTertiary

/**
 * Chamfered cyber polygon shape matching CSS:
 * clip-path: polygon(0 0, calc(100% - 18px) 0, 100% 18px, 100% 100%, 18px 100%, 0 calc(100% - 18px))
 */
fun chamferedShape(cutSize: Dp = 18.dp): Shape = GenericShape { size, _ ->
    val c = minOf(cutSize.value * 2.5f, size.minDimension * 0.45f)
    moveTo(0f, 0f)
    lineTo(size.width - c, 0f)
    lineTo(size.width, c)
    lineTo(size.width, size.height)
    lineTo(c, size.height)
    lineTo(0f, size.height - c)
    close()
}

/**
 * Exact pixel-accurate chamfered path helper for drawBehind neon glows.
 */
private fun buildChamferPath(width: Float, height: Float, cutPx: Float, expandPx: Float = 0f): Path {
    val c = cutPx + expandPx * 0.5f
    val l = -expandPx
    val t = -expandPx
    val r = width + expandPx
    val b = height + expandPx
    return Path().apply {
        moveTo(l, t)
        lineTo(r - c, t)
        lineTo(r, t + c)
        lineTo(r, b)
        lineTo(l + c, b)
        lineTo(l, b - c)
        close()
    }
}

/**
 * Slanted cyber action button matching CSS .go:
 * clip-path: polygon(10px 0, 100% 0, calc(100% - 10px) 100%, 0 100%)
 */
fun slantedButtonShape(slant: Dp = 10.dp): Shape = GenericShape { size, _ ->
    val s = minOf(slant.value * 2.2f, size.width * 0.25f)
    moveTo(s, 0f)
    lineTo(size.width, 0f)
    lineTo(size.width - s, size.height)
    lineTo(0f, size.height)
    close()
}

/**
 * Exact match to hkdownloader.online .bx glowing chamfered input box:
 * - Animated moving neon border (Orange -> Cyan -> Violet -> Orange)
 * - Soft outer glow around the chamfered silhouette
 * - Slanted glowing orange PASTE / DOWNLOAD button with diagonal white light sheen
 */
@Composable
fun CyberGlowingInputBox(
    value: String,
    onValueChange: (String) -> Unit,
    isAnalyzing: Boolean,
    onActionClick: () -> Unit,
    onClearClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val cutDp = 16.dp
    val cutPx = with(density) { cutDp.toPx() }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    val transition = rememberInfiniteTransition(label = "cyberInput")
    val borderShift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 5000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "borderShift"
    )
    val sheenShift by transition.animateFloat(
        initialValue = -0.6f,
        targetValue = 1.6f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "btnSheen"
    )
    val glowPulse by transition.animateFloat(
        initialValue = 0.30f,
        targetValue = 0.58f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glowPulse"
    )

    val outerShape = remember(cutDp) {
        GenericShape { size, _ ->
            addPath(buildChamferPath(size.width, size.height, cutPx, 0f))
        }
    }
    val innerShape = remember(cutDp) {
        GenericShape { size, _ ->
            addPath(buildChamferPath(size.width, size.height, (cutPx - 1f).coerceAtLeast(4f), 0f))
        }
    }
    val btnShape = remember { slantedButtonShape(10.dp) }

    val w = maxOf(boxSize.width.toFloat(), 400f)
    val shiftPx = borderShift * w * 2f
    val movingBorderBrush = Brush.linearGradient(
        colors = listOf(
            AccentOrange,
            AccentCyan,
            AccentViolet,
            AccentOrange,
            AccentCyan,
            AccentViolet,
            AccentOrange
        ),
        start = Offset(-shiftPx, 0f),
        end = Offset(-shiftPx + w * 2f, w * 0.4f)
    )

    // Outer neon drop glow behind chamfered frame
    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { boxSize = it }
            .drawBehind {
                val p1 = buildChamferPath(size.width, size.height, cutPx, 4.dp.toPx())
                drawPath(
                    path = p1,
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            AccentCyan.copy(alpha = glowPulse * 0.45f),
                            AccentViolet.copy(alpha = glowPulse * 0.45f),
                            AccentOrange.copy(alpha = glowPulse * 0.65f)
                        )
                    ),
                    style = Stroke(width = 8.dp.toPx())
                )
                val p2 = buildChamferPath(size.width, size.height, cutPx, 1.5.dp.toPx())
                drawPath(
                    path = p2,
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            AccentCyan.copy(alpha = glowPulse * 0.65f),
                            AccentViolet.copy(alpha = glowPulse * 0.55f),
                            AccentOrange.copy(alpha = glowPulse * 0.85f)
                        )
                    ),
                    style = Stroke(width = 3.dp.toPx())
                )
            }
            .clip(outerShape)
            .background(movingBorderBrush)
            .padding(1.8.dp)
    ) {
        // Inner dark chamfered surface
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp)
                .clip(innerShape)
                .background(Color(0xEB080D1C))
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 6.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = "Paste video link here (YouTube, TikTok, Insta...)",
                        color = TextTertiary,
                        fontSize = 13.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    textStyle = TextStyle(color = TextPrimary, fontSize = 13.5.sp),
                    singleLine = true,
                    cursorBrush = SolidColor(AccentOrange),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onActionClick() }),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (value.isNotEmpty() && !isAnalyzing) {
                IconButton(
                    onClick = onClearClick,
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Clear URL",
                        tint = TextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Spacer(modifier = Modifier.width(2.dp))
            }

            // Slanted shimmering orange action button (.go)
            val buttonLabel = when {
                isAnalyzing -> "READING"
                value.trim().isEmpty() -> "PASTE"
                else -> "GO"
            }

            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .drawBehind {
                        drawRect(
                            color = AccentOrange.copy(alpha = glowPulse * 0.75f),
                            topLeft = Offset(-3.dp.toPx(), -2.dp.toPx()),
                            size = size.copy(
                                width = size.width + 6.dp.toPx(),
                                height = size.height + 4.dp.toPx()
                            )
                        )
                    }
                    .clip(btnShape)
                    .background(Brush.linearGradient(listOf(AccentOrangeLight, AccentOrange)))
                    .drawWithContent {
                        drawContent()
                        // Diagonal white shimmer sweeping across button
                        val sw = size.width * 0.45f
                        val sx = sheenShift * size.width
                        drawRect(
                            brush = Brush.linearGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.White.copy(alpha = 0.55f),
                                    Color.Transparent
                                ),
                                start = Offset(sx - sw, 0f),
                                end = Offset(sx + sw, size.height)
                            )
                        )
                    }
                    .clickable(enabled = !isAnalyzing) { onActionClick() }
                    .padding(horizontal = 22.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isAnalyzing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CircularProgressIndicator(
                            color = Color(0xFF1A0B00),
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = buttonLabel,
                            color = Color(0xFF1A0B00),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.8.sp
                        )
                    }
                } else {
                    Text(
                        text = buttonLabel,
                        color = Color(0xFF1A0B00),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp
                    )
                }
            }
        }
    }
}

/**
 * Exact match to hkdownloader.online TOTAL DOWNLOADS glowing cyan glass card.
 */
@Composable
fun CyberStatsPill(
    totalDownloads: Int,
    activeCount: Int,
    modifier: Modifier = Modifier
) {
    val pulse by rememberInfiniteTransition(label = "statsDot").animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "dotAlpha"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                drawRoundRect(
                    color = AccentCyan.copy(alpha = 0.14f),
                    topLeft = Offset(-3.dp.toPx(), -3.dp.toPx()),
                    size = size.copy(
                        width = size.width + 6.dp.toPx(),
                        height = size.height + 6.dp.toPx()
                    ),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(21.dp.toPx()),
                    style = Stroke(width = 6.dp.toPx())
                )
            }
            .clip(RoundedCornerShape(18.dp))
            .background(
                Brush.linearGradient(
                    listOf(Color(0x14FFFFFF), Color(0x05FFFFFF))
                )
            )
            .border(1.dp, AccentCyan.copy(alpha = 0.38f), RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(AccentGreen.copy(alpha = pulse))
                    )
                    Text(
                        text = "TOTAL DOWNLOADS",
                        color = AccentCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (activeCount > 0) "$activeCount active on this device" else "Videos Processed on Device",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }

            Text(
                text = "%,d".format(totalDownloads),
                style = TextStyle(
                    color = Color.White,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.8.sp,
                    shadow = Shadow(
                        color = AccentCyan.copy(alpha = 0.65f),
                        blurRadius = 16f
                    )
                )
            )
        }
    }
}

private data class PlatformChipItem(val label: String, val color: Color)

private val platformChips = listOf(
    PlatformChipItem("YouTube 4K", Color(0xFFEF4444)),
    PlatformChipItem("TikTok No-WM", Color(0xFF22D3EE)),
    PlatformChipItem("Instagram Reels", Color(0xFFEC4899)),
    PlatformChipItem("Facebook HD", Color(0xFF3B82F6)),
    PlatformChipItem("Twitter / X", Color(0xFF38BDF8)),
    PlatformChipItem("Reddit Sound", Color(0xFFFF6A1F)),
    PlatformChipItem("Google Drive", Color(0xFF10B981)),
    PlatformChipItem("Dropbox", Color(0xFF60A5FA)),
    PlatformChipItem("Snapchat", Color(0xFFEAB308)),
    PlatformChipItem("Vimeo 4K", Color(0xFF06B6D4)),
    PlatformChipItem("Twitch 60fps", Color(0xFFA855F7)),
    PlatformChipItem("Pinterest", Color(0xFFE11D48)),
    PlatformChipItem("SoundCloud", Color(0xFFFF5500)),
    PlatformChipItem("Dailymotion", Color(0xFF0284C7))
)

/**
 * Exact match to hkdownloader.online "Dedicated Platform Downloaders (50+)" collapsible bar.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CyberPlatformsAccordion(
    onPlatformClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x0AFFFFFF))
            .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(14.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Language,
                    contentDescription = null,
                    tint = AccentCyan,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "Dedicated Platform Downloaders (50+)",
                    color = TextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = AccentCyan,
                modifier = Modifier
                    .size(18.dp)
                    .rotate(if (expanded) 180f else 0f)
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                platformChips.forEach { chip ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(chip.color.copy(alpha = 0.14f))
                            .border(1.dp, chip.color.copy(alpha = 0.4f), RoundedCornerShape(999.dp))
                            .clickable { onPlatformClick(chip.label) }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = chip.label,
                            color = chip.color,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
