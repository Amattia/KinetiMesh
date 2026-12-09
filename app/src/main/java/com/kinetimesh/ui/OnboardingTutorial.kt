package com.kinetimesh.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kinetimesh.R
import kotlinx.coroutines.launch

private data class TutorialPage(
    val titleRes: Int,
    val descRes: Int,
    val icon: ImageVector,
    val accent: Color
)

@Composable
fun OnboardingTutorialScreen(
    onFinish: () -> Unit
) {
    val pages = listOf(
        TutorialPage(R.string.tut_1_title, R.string.tut_1_desc, Icons.Default.ViewInAr, Scan3DColors.CyanPrimary),
        TutorialPage(R.string.tut_2_title, R.string.tut_2_desc, Icons.Default.Autorenew, Color(0xFF538DFF)),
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
                        .padding(horizontal = 28.dp, vertical = 36.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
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
