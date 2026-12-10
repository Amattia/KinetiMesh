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

private enum class TutorialDiagramType {
    NONE,
    TURNTABLE_SETUP,
    AR_THREE_LEVELS
}

private data class TutorialPage(
    val titleRes: Int,
    val descRes: Int,
    val icon: ImageVector,
    val accent: Color,
    val diagramType: TutorialDiagramType = TutorialDiagramType.NONE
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
            dotColor = midColor,
            title = stringResource(R.string.ar_level_mid_title),
            desc = stringResource(R.string.ar_level_mid_desc)
        )
        Spacer(Modifier.height(6.dp))
        LevelLegendRow(
            dotColor = lowColor,
            title = stringResource(R.string.ar_level_low_title),
            desc = stringResource(R.string.ar_level_low_desc)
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

/**
 * Reusable visual diagram explaining how to position the tablet/phone relative to the Turntable & A4 mat:
 * - Tablet FIXED on a stand (or resting on elbows) at 30–45 cm distance, tilted 30°–45° diagonally down
 * - Framing BOTH the object in the center AND the 8 black markers on the white A4 sheet
 * - Rotating ONLY the turntable/mat in ~15° steps (24 photos total, min 12)
 */
@Composable
fun TurntableSetupDiagram(modifier: Modifier = Modifier) {
    val cyan = Color(0xFF29D8FF)
    val emerald = Color(0xFF00E676)
    val amber = Color(0xFFFFCA28)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(136.dp)
                .background(Color(0xFF09101C), RoundedCornerShape(14.dp))
        ) {
            val tableY = size.height * 0.80f
            val plateCx = size.width * 0.30f
            val plateRx = size.width * 0.19f
            val plateRy = size.height * 0.11f

            // Desk line
            drawLine(
                color = Color.White.copy(alpha = 0.20f),
                start = Offset(size.width * 0.05f, tableY + plateRy + 4f),
                end = Offset(size.width * 0.95f, tableY + plateRy + 4f),
                strokeWidth = 2f
            )

            // White A4 mat / turntable ellipse in perspective
            drawOval(
                color = Color(0xFFE8EEF5),
                topLeft = Offset(plateCx - plateRx, tableY - plateRy),
                size = Size(plateRx * 2f, plateRy * 2f)
            )
            drawOval(
                color = emerald.copy(alpha = 0.75f),
                topLeft = Offset(plateCx - plateRx, tableY - plateRy),
                size = Size(plateRx * 2f, plateRy * 2f),
                style = Stroke(width = 2.5f)
            )

            // 8 black calibration markers around the A4 mat ring (marker #0 larger)
            for (i in 0 until 8) {
                val ang = (2.0 * Math.PI * i) / 8.0
                val mx = plateCx + (plateRx * 0.78f * cos(ang)).toFloat()
                val my = tableY + (plateRy * 0.75f * sin(ang)).toFloat()
                val mr = if (i == 0) 5.2f else 3.3f
                drawCircle(color = Color(0xFF111824), radius = mr, center = Offset(mx, my))
            }

            // Rotation arrow below plate showing ONLY the plate rotates (15° x 24)
            drawArc(
                color = emerald,
                startAngle = 15f,
                sweepAngle = 150f,
                useCenter = false,
                topLeft = Offset(plateCx - plateRx * 0.95f, tableY - plateRy * 0.4f),
                size = Size(plateRx * 1.9f, plateRy * 2.1f),
                style = Stroke(width = 3f, cap = StrokeCap.Round)
            )

            // 3D object standing in center of mat
            val objW = size.width * 0.11f
            val objH = size.height * 0.28f
            val objTopLeft = Offset(plateCx - objW * 0.5f, tableY - objH)
            val objCenter = Offset(plateCx, tableY - objH * 0.42f)
            drawRoundRect(
                color = Color(0xFF284264),
                topLeft = objTopLeft,
                size = Size(objW, objH),
                cornerRadius = CornerRadius(8f, 8f)
            )
            drawRoundRect(
                color = cyan.copy(alpha = 0.8f),
                topLeft = objTopLeft,
                size = Size(objW, objH),
                cornerRadius = CornerRadius(8f, 8f),
                style = Stroke(width = 2.2f)
            )

            // Fixed Tablet / Device on a stand on the right (~38° elevation, 30-45 cm distance)
            val camPos = Offset(size.width * 0.80f, size.height * 0.25f)
            val standBaseY = tableY + plateRy + 4f
            // Stand base & vertical arm holding the tablet FIXED
            drawLine(
                color = Color.White.copy(alpha = 0.45f),
                start = Offset(camPos.x + 12f, standBaseY),
                end = Offset(camPos.x + 4f, camPos.y + 10f),
                strokeWidth = 4f,
                cap = StrokeCap.Round
            )
            drawLine(
                color = Color.White.copy(alpha = 0.55f),
                start = Offset(camPos.x - 10f, standBaseY),
                end = Offset(camPos.x + 26f, standBaseY),
                strokeWidth = 4.5f,
                cap = StrokeCap.Round
            )
            // Tilted tablet body (angled ~38° looking down toward the plate)
            drawLine(
                color = cyan,
                start = Offset(camPos.x - 10f, camPos.y - 16f),
                end = Offset(camPos.x + 10f, camPos.y + 16f),
                strokeWidth = 7f,
                cap = StrokeCap.Round
            )
            drawCircle(color = Color.White, radius = 3.5f, center = camPos)

            // Viewing frustum rays showing camera frames BOTH top/side of object AND A4 marker ring!
            val upperTarget = Offset(plateCx - plateRx * 0.85f, tableY - objH * 1.05f)
            val lowerTarget = Offset(plateCx + plateRx * 0.90f, tableY + plateRy * 0.85f)
            drawLine(
                color = cyan.copy(alpha = 0.42f),
                start = camPos,
                end = upperTarget,
                strokeWidth = 2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 6f))
            )
            drawLine(
                color = cyan.copy(alpha = 0.42f),
                start = camPos,
                end = lowerTarget,
                strokeWidth = 2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 6f))
            )
            // Central optical axis (30°–45° angle)
            drawLine(
                color = amber,
                start = camPos,
                end = objCenter,
                strokeWidth = 3f,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 6f))
            )
            // Horizontal reference & 30°–45° elevation arc at object center
            val arcR = size.width * 0.13f
            drawLine(
                color = amber.copy(alpha = 0.45f),
                start = objCenter,
                end = Offset(objCenter.x + arcR * 1.25f, objCenter.y),
                strokeWidth = 2f
            )
            drawArc(
                color = amber,
                startAngle = -36f,
                sweepAngle = 36f,
                useCenter = false,
                topLeft = Offset(objCenter.x - arcR, objCenter.y - arcR),
                size = Size(arcR * 2f, arcR * 2f),
                style = Stroke(width = 2.8f)
            )
        }

        Spacer(Modifier.height(10.dp))

        LevelLegendRow(
            dotColor = cyan,
            title = stringResource(R.string.tt_step_1_title),
            desc = stringResource(R.string.tt_step_1_desc)
        )
        Spacer(Modifier.height(6.dp))
        LevelLegendRow(
            dotColor = emerald,
            title = stringResource(R.string.tt_step_2_title),
            desc = stringResource(R.string.tt_step_2_desc)
        )
        Spacer(Modifier.height(6.dp))
        LevelLegendRow(
            dotColor = amber,
            title = stringResource(R.string.tt_step_3_title),
            desc = stringResource(R.string.tt_step_3_desc)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.tt_diagram_hint),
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
            R.string.tut_tt_setup_title,
            R.string.tut_tt_setup_desc,
            Icons.Default.Autorenew,
            Scan3DColors.EmeraldOk,
            diagramType = TutorialDiagramType.TURNTABLE_SETUP
        ),
        TutorialPage(
            R.string.tut_ar_levels_title,
            R.string.tut_ar_levels_desc,
            Icons.Default.CameraAlt,
            Scan3DColors.CyanPrimary,
            diagramType = TutorialDiagramType.AR_THREE_LEVELS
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
                            vertical = if (page.diagramType != TutorialDiagramType.NONE) 20.dp else 36.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (page.diagramType != TutorialDiagramType.NONE) {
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
                        Spacer(Modifier.height(12.dp))
                        when (page.diagramType) {
                            TutorialDiagramType.TURNTABLE_SETUP -> TurntableSetupDiagram()
                            TutorialDiagramType.AR_THREE_LEVELS -> ArThreeLevelsDiagram()
                            TutorialDiagramType.NONE -> Unit
                        }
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
