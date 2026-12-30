package com.example.apexdownloader.ui.main

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.apexdownloader.data.DownloadItem
import com.example.apexdownloader.theme.AccentCyan
import com.example.apexdownloader.theme.AccentOrange
import com.example.apexdownloader.theme.AccentViolet
import com.example.apexdownloader.theme.BgDark
import com.example.apexdownloader.theme.GreenActive
import com.example.apexdownloader.theme.RedFailed
import kotlinx.coroutines.delay

enum class AmbientState { Idle, Analyzing, Downloading, Completed, Failed }

@Composable
fun rememberAmbientState(
    isAnalyzing: Boolean,
    downloads: List<DownloadItem>
): AmbientState {
    var flashState by remember { mutableStateOf<AmbientState?>(null) }
    val previousStatuses = remember { mutableMapOf<String, String>() }

    val statusSnapshot = downloads.map { it.id to it.status }
    LaunchedEffect(statusSnapshot) {
        for ((id, status) in statusSnapshot) {
            val previous = previousStatuses[id]
            if (previous != status) {
                when (status) {
                    "completed" -> flashState = AmbientState.Completed
                    "failed" -> flashState = AmbientState.Failed
                }
            }
            previousStatuses[id] = status
        }
    }

    LaunchedEffect(flashState) {
        if (flashState != null) {
            delay(2500)
            flashState = null
        }
    }

    return when {
        isAnalyzing -> AmbientState.Analyzing
        flashState != null -> flashState!!
        downloads.any { it.status == "downloading" } -> AmbientState.Downloading
        else -> AmbientState.Idle
    }
}

private fun colorsForState(state: AmbientState): Triple<Color, Color, Color> = when (state) {
    AmbientState.Idle -> Triple(AccentOrange, AccentCyan, AccentViolet)
    AmbientState.Analyzing -> Triple(AccentViolet, AccentCyan, AccentViolet)
    AmbientState.Downloading -> Triple(AccentOrange, AccentOrange, AccentCyan)
    AmbientState.Completed -> Triple(GreenActive, AccentCyan, GreenActive)
    AmbientState.Failed -> Triple(RedFailed, RedFailed, AccentOrange)
}

/**
 * Exact Jetpack Compose match to hkdownloader.online (.hk-app background,
 * 26dp fading cyber grid, and 6-second continuous glowing cyan scan line).
 */
@Composable
fun AmbientGlowBackground(state: AmbientState, modifier: Modifier = Modifier) {
    val (targetTopLeft, targetMidRight, targetBottomLeft) = colorsForState(state)

    val topLeftColor by animateColorAsState(targetTopLeft, tween(900), label = "glowTL")
    val midRightColor by animateColorAsState(targetMidRight, tween(900), label = "glowMR")
    val bottomLeftColor by animateColorAsState(targetBottomLeft, tween(900), label = "glowBL")

    val infiniteTransition = rememberInfiniteTransition(label = "hkCyberBg")
    val scanProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 6000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "scanBeamY"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BgDark)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // 1. Radial glow: top-left warm orange
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(topLeftColor.copy(alpha = 0.28f), Color.Transparent),
                    center = Offset(0f, 0f),
                    radius = w * 0.95f
                ),
                size = size
            )

            // 2. Radial glow: mid-right cyan
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(midRightColor.copy(alpha = 0.20f), Color.Transparent),
                    center = Offset(w, h * 0.55f),
                    radius = w * 0.85f
                ),
                size = size
            )

            // 3. Radial glow: bottom-left violet
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(bottomLeftColor.copy(alpha = 0.20f), Color.Transparent),
                    center = Offset(w * 0.2f, h),
                    radius = w * 0.75f
                ),
                size = size
            )

            // 4. 26dp cyber grid softly fading toward bottom 85%
            val gridStep = 26.dp.toPx()
            val gridBaseColor = Color(0xFF78B4FF)
            val maxFadeY = h * 0.88f

            var x = 0f
            while (x <= w) {
                drawLine(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            gridBaseColor.copy(alpha = 0.065f),
                            gridBaseColor.copy(alpha = 0.03f),
                            Color.Transparent
                        ),
                        startY = 0f,
                        endY = maxFadeY
                    ),
                    start = Offset(x, 0f),
                    end = Offset(x, maxFadeY),
                    strokeWidth = 1f
                )
                x += gridStep
            }

            var y = 0f
            while (y <= maxFadeY) {
                val alphaFactor = (1f - (y / maxFadeY)).coerceIn(0f, 1f)
                drawLine(
                    color = gridBaseColor.copy(alpha = 0.065f * alphaFactor),
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = 1f
                )
                y += gridStep
            }

            // 5. Continuous moving glowing cyan scan line (120dp tall beam)
            val beamHeight = 120.dp.toPx()
            val beamTop = -beamHeight + scanProgress * (h + beamHeight)
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        AccentCyan.copy(alpha = 0.11f),
                        Color.Transparent
                    ),
                    startY = beamTop,
                    endY = beamTop + beamHeight
                ),
                topLeft = Offset(0f, beamTop),
                size = Size(w, beamHeight)
            )
            // Crisp glowing scan line edge at center of beam
            val lineY = beamTop + beamHeight * 0.55f
            if (lineY in 0f..h) {
                drawLine(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            Color.Transparent,
                            AccentCyan.copy(alpha = 0.22f),
                            Color.Transparent
                        )
                    ),
                    start = Offset(0f, lineY),
                    end = Offset(w, lineY),
                    strokeWidth = 1.5f
                )
            }
        }
    }
}
