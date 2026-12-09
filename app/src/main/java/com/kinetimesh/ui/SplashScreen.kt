package com.kinetimesh.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kinetimesh.R
import com.kinetimesh.nativebridge.NativeScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun SplashScreen(
    onInitialized: (vulkanSupported: Boolean) -> Unit
) {
    val context = LocalContext.current
    var progress by remember { mutableFloatStateOf(0.05f) }
    var statusText by remember { mutableStateOf(context.getString(R.string.splash_init)) }

    val infiniteTransition = rememberInfiniteTransition(label = "spinner")
    val spinAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1050, easing = LinearEasing)
        ),
        label = "spinAngle"
    )

    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing),
        label = "progress"
    )

    LaunchedEffect(Unit) {
        delay(350)
        progress = 0.35f
        statusText = context.getString(R.string.splash_loading_ndk)

        val vulkan = withContext(Dispatchers.Default) {
            runCatching { NativeScanner.nativeIsVulkanSupported() }.getOrDefault(false)
        }
        delay(450)
        progress = 0.75f
        statusText = context.getString(
            if (vulkan) R.string.splash_vulkan else R.string.splash_multithread
        )
        delay(550)
        progress = 1.0f
        statusText = context.getString(R.string.splash_ready)
        delay(250)
        onInitialized(vulkan)
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A101B))
    ) {
        val isLandscapeOrWide = maxWidth >= maxHeight || maxWidth >= 600.dp

        Image(
            painter = painterResource(id = R.drawable.splash_bg),
            contentDescription = "KinetiMesh Splash",
            contentScale = if (isLandscapeOrWide) ContentScale.Fit else ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )

        // Clean dark gradient over the bottom loader region so the live animated loader replaces the static one
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.20f)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            Color(0xFF0B121F).copy(alpha = 0.96f),
                            Color(0xFF090F1A)
                        )
                    )
                )
        )

        // Animated glowing cyan ring spinner + progress bar + "Inizializzazione..."
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 40.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Glowing cyan circular arc loader
            Canvas(modifier = Modifier.size(30.dp)) {
                rotate(spinAngle) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            colors = listOf(
                                Color(0x0042E8FF),
                                Color(0xFF29B6F6),
                                Color(0xFF7CEEFF)
                            )
                        ),
                        startAngle = 0f,
                        sweepAngle = 265f,
                        useCenter = false,
                        style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Glowing progress bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(7.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xFF0E1A2B))
                    .border(
                        width = 1.dp,
                        color = Color(0xFF284664),
                        shape = RoundedCornerShape(50)
                    )
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedProgress.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(
                            Brush.horizontalGradient(
                                colors = listOf(
                                    Color(0xFF1976D2),
                                    Color(0xFF29D8FF),
                                    Color(0xFF9BF4FF)
                                )
                            )
                        )
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = statusText,
                color = Color(0xFFB3C7D9),
                fontSize = 12.sp,
                fontWeight = FontWeight.Normal,
                style = MaterialTheme.typography.labelMedium
            )
        }
    }
}
