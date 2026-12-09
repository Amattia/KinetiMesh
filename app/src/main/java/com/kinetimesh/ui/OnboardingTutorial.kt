package com.kinetimesh.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kinetimesh.R
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

private data class TutorialPage(
    val titleRes: Int,
    val descRes: Int,
    val icon: ImageVector,
    val accent: Color,
    val showArLevelsDiagram: Boolean = false
)

/**
 * Reusable visual illustration explaining the 3 Free AR capture heights:
 * 1) Low (lower device to object level)
 * 2) Center (~30° angled toward center)
 * 3) Top (perpendicular from above)
 * Used in both the Onboarding Tutorial and the in-scan Help dialog.
 */
@Composable
fun ArThreeLevelsDiagram(modifier: Modifier = Modifier) {
    val lowColor = Color(0xFF00E676)
    val midColor = Color(0xFF29B6F6)
    val topColor = Color(0xFFFFCA28)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
                .background(Color(0xFF09101C), RoundedCornerShape(14.dp))
        ) {
            val baseY = size.height * 0.84f
            val objCx = size.width * 0.34f
            val objW = size.width * 0.14f
            val objH = size.height * 0.32f
            val objCenter = Offset(objCx, baseY - objH * 0.5f)
            val orbitR = size.height * 0.66f

            // Table surface line
            drawLine(
                color = Color.White.copy(alpha = 0.25f),
                start = Offset(size.width * 0.08f, baseY),
                end = Offset(size.width * 0.92f, baseY),
                strokeWidth = 2.5f
            )

            // Stylized 3D object in center
            drawRoundRect(
                color = Color(0xFF263852),
                topLeft = Offset(objCx - objW * 0.5f, baseY - objH),
                size = Size(objW, objH),
                cornerRadius = CornerRadius(10f, 10f)
            )
            drawRoundRect(
                color = Color(0xFF64B5F6).copy(alpha = 0.7f),
                topLeft = Offset(objCx - objW * 0.5f, baseY - objH),
                size = Size(objW, objH),
                cornerRadius = CornerRadius(10f, 10f),
                style = Stroke(width = 2.5f)
            )

            // Quarter-dome orbit arc (0° to 85°)
            drawArc(
                color = Color.White.copy(alpha = 0.22f),
                startAngle = -85f,
                sweepAngle = 85f,
                useCenter = false,
                topLeft = Offset(objCenter.x - orbitR, objCenter.y - orbitR),
                size = Size(orbitR * 2, orbitR * 2),
                style = Stroke(
                    width = 2.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
                )
            )

            // 3 camera positions along the dome: Low (8°), Mid (34°), Top (76° near-perpendicular)
            val levels = listOf(
                8.0 to lowColor,
                34.0 to midColor,
                76.0 to topColor
            )
            for ((deg, col) in levels) {
                val rad = Math.toRadians(deg)
                val camPos = Offset(
                    objCenter.x + (orbitR * cos(rad)).toFloat(),
                    objCenter.y - (orbitR * sin(rad)).toFloat()
                )
                // Sightline ray pointing at object center
                drawLine(
                    color = col.copy(alpha = 0.75f),
                    start = camPos,
                    end = objCenter,
                    strokeWidth = 3f,
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
                )
                // Camera halo & body
                drawCircle(color = col.copy(alpha = 0.25f), radius = 15f, center = camPos)
                drawCircle(color = col, radius = 8f, center = camPos)
                drawCircle(color = Color.White, radius = 3f, center = camPos)
            }
            // Object center dot
            drawCircle(color = Color.White, radius = 4f, center = objCenter)
        }

        Spacer(Modifier.height(10.dp))

        LevelLegendRow(
            dotColor = lowColor,
            title = stringResource(R.string.ar_level_low_title),
            desc = stringResource(R.string.ar_level_low_desc)
        )
        Spacer(Modifier.height(6.dp))
        LevelLegendRow(
            dotColor = midColor,
            title = stringResource(R.string.ar_level_mid_title),
            desc = stringResource(R.string.ar_level_mid_desc)
        )
        Spacer(Modifier.height(6.dp))
        LevelLegendRow(
            dotColor = topColor,
            title = stringResource(R.string.ar_level_high_title),
            desc = stringResource(R.string.ar_level_high_desc)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.ar_dome_colors_hint),
            style = MaterialTheme.typography.labelSmall,
            color = Scan3DColors.TextSecondary,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun LevelLegendRow(dotColor: Color, title: String, desc: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.05f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(dotColor, CircleShape)
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            Text(
                text = desc,
                style = MaterialTheme.typography.labelSmall,
                color = Scan3DColors.TextSecondary
            )
        }
    }
}

@Composable
fun OnboardingTutorialScreen(
    onFinish: () -> Unit
) {
    val pages = listOf(
        TutorialPage(R.string.tut_1_title, R.string.tut_1_desc, Icons.Default.ViewInAr, Scan3DColors.CyanPrimary),
        TutorialPage(R.string.tut_2_title, R.string.tut_2_desc, Icons.Default.Autorenew, Color(0xFF538DFF)),
        TutorialPage(
            R.string.tut_ar_levels_title,
            R.string.tut_ar_levels_desc,
            Icons.Default.CameraAlt,
            Scan3DColors.CyanPrimary,
            showArLevelsDiagram = true
        ),
        TutorialPage(R.string.tut_3_title, R.string.tut_3_desc, Icons.Default.Lightbulb, Color(0xFFFFCA28)),
        TutorialPage(R.string.tut_4_title, R.string.tut_4_desc, Icons.Default.Share, Scan3DColors.EmeraldOk)
    )

    val pagerState = rememberPagerState(pageCount = { pages.size })
    val scope = rememberCoroutineScope()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Scan3DColors.BgDeep)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(20.dp)
    ) {
        // Top Skip button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.tut_step_label, pagerState.currentPage + 1, pages.size),
                style = MaterialTheme.typography.labelMedium,
                color = Scan3DColors.TextSecondary
            )
            TextButton(onClick = onFinish) {
                Text(stringResource(R.string.tut_skip), color = Scan3DColors.CyanPrimary)
            }
        }

        // Center Pager Card (responsive max width for tablets)
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .align(Alignment.Center)
        ) { pageIdx ->
            val page = pages[pageIdx]
            Surface(
                color = Scan3DColors.SurfaceCard,
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.dp, page.accent.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp)
            ) {
                Column(
                    modifier = Modifier
                        .background(
                            Brush.verticalGradient(
                                listOf(page.accent.copy(alpha = 0.14f), Color.Transparent)
                            )
                        )
                        .padding(
                            horizontal = 24.dp,
                            vertical = if (page.showArLevelsDiagram) 22.dp else 36.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (page.showArLevelsDiagram) {
                        Text(
                            text = stringResource(page.titleRes),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = Scan3DColors.TextPrimary,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(page.descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = Scan3DColors.TextSecondary,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(14.dp))
                        ArThreeLevelsDiagram()
                    } else {
                        Box(
                            modifier = Modifier
                                .size(84.dp)
                                .background(page.accent.copy(alpha = 0.16f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = page.icon,
                                contentDescription = null,
                                tint = page.accent,
                                modifier = Modifier.size(42.dp)
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        Text(
                            text = stringResource(page.titleRes),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = Scan3DColors.TextPrimary,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = stringResource(page.descRes),
                            style = MaterialTheme.typography.bodyLarge,
                            color = Scan3DColors.TextSecondary,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }

        // Bottom Dots + Next / Start Button
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .align(Alignment.BottomCenter),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(pages.size) { idx ->
                    val selected = idx == pagerState.currentPage
                    Box(
                        modifier = Modifier
                            .height(8.dp)
                            .width(if (selected) 24.dp else 8.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) Scan3DColors.CyanPrimary
                                else Scan3DColors.BorderSubtle
                            )
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            val isLast = pagerState.currentPage == pages.lastIndex
            Button(
                onClick = {
                    if (isLast) {
                        onFinish()
                    } else {
                        scope.launch {
                            pagerState.animateScrollToPage(pagerState.currentPage + 1)
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    text = stringResource(if (isLast) R.string.tut_start else R.string.tut_next),
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
