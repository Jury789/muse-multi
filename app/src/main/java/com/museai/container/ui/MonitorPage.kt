package com.museai.container.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

@Composable
fun MonitorPage(
    accounts: List<MuseAccount>,
    telemetry: HomeTelemetry,
    dailyActivity: List<DailyActivityPoint>,
    onRefreshTelemetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Counts here are workers only: the Boss is not a Muse worker
    // and must not inflate account/open totals.
    val workers = remember(accounts) { accounts.filter { !it.isBoss } }
    val activeCount = remember(workers) { workers.count { it.status == AccountStatus.ACTIVE } }
    val newCount = remember(workers) { workers.count { it.status == AccountStatus.NEW } }
    val totalOpens = remember(workers) { workers.sumOf { it.openCount } }
    val totalDurationSeconds = remember(workers) { workers.sumOf { it.totalSessionSeconds } }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 12.dp,
            bottom = 112.dp
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "monitor_header", contentType = "header") {
            MonitorHeaderBlock(
                eyebrow = "MUSE MULTI • TELEMETRY",
                title = "System Monitor",
                subtitle = "Statistik sesi, RAM, storage & probe",
                telemetry = telemetry,
                onRefresh = onRefreshTelemetry
            )
        }

        item(key = "meta_strip", contentType = "meta_strip") {
            MonitorMetaStrip(
                accountsCount = workers.size,
                telemetry = telemetry
            )
        }

        item(key = "hero_summary", contentType = "hero_summary") {
            HeroSessionSummaryCard(
                totalAccounts = workers.size,
                activeCount = activeCount,
                newCount = newCount,
                totalOpens = totalOpens,
                totalDurationSeconds = totalDurationSeconds,
                cookieCount = telemetry.cookieProfileCount
            )
        }

        item(key = "agent_ops", contentType = "agent_ops") {
            AccountOpsSummaryCard(accounts = workers)
        }

        item(key = "hero_activity", contentType = "hero_activity") {
            HeroActivityAndDistributionCard(
                accounts = workers,
                dailyActivity = dailyActivity
            )
        }

        item(key = "telemetry_grid", contentType = "telemetry_grid") {
            TelemetryKpiGrid(
                telemetry = telemetry,
                onProbeClick = onRefreshTelemetry
            )
        }

        item(key = "account_quotas", contentType = "account_quotas") {
            AccountQuotaSummaryCard(accounts = workers)
        }
    }
}

@Composable
private fun MonitorMetaStrip(
    accountsCount: Int,
    telemetry: HomeTelemetry
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HeaderMetaPill(
                label = "Profil",
                value = "$accountsCount Akun",
                valueBg = MuseColors.SurfaceSand,
                valueColor = MuseColors.Ink,
                modifier = Modifier.weight(1f)
            )
            HeaderMetaPill(
                label = "Cookie pekerja",
                value = "${telemetry.cookieProfileCount}/$accountsCount tersimpan",
                valueBg = MuseColors.LavenderSoft,
                valueColor = MuseColors.LavenderDeep,
                modifier = Modifier.weight(1f)
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HeaderMetaPill(
                label = "Tab RAM",
                value = "${telemetry.warmWebViewCount} Warm",
                valueBg = MuseColors.TealBg,
                valueColor = MuseColors.TealInk,
                modifier = Modifier.weight(1f)
            )
            val probePillValue = when {
                telemetry.isProbing -> "Sync..."
                telemetry.museOnline == true -> "${telemetry.museLatencyMs ?: 0} ms"
                telemetry.museOnline == false -> "Offline"
                else -> "-- ms"
            }
            val probePillBg = if (telemetry.museOnline == false) MuseColors.PinkSoft else MuseColors.YellowBg
            val probePillText = if (telemetry.museOnline == false) MuseColors.PinkDeep else MuseColors.YellowInk
            HeaderMetaPill(
                label = "muse.ai",
                value = probePillValue,
                valueBg = probePillBg,
                valueColor = probePillText,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun HeaderMetaPill(
    label: String,
    value: String,
    valueBg: Color,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MuseColors.SurfaceWhite,
        border = BorderStroke(1.dp, MuseColors.BorderSubtle)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MuseColors.TextMuted,
                maxLines = 1
            )
            Surface(
                shape = CircleShape,
                color = valueBg
            ) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelMedium,
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun HeroSessionSummaryCard(
    totalAccounts: Int,
    activeCount: Int,
    newCount: Int,
    totalOpens: Int,
    totalDurationSeconds: Long,
    cookieCount: Int
) {
    val activeRatio = if (totalAccounts > 0) activeCount.toFloat() / totalAccounts else 0f
    val animatedRatio by animateFloatAsState(
        targetValue = activeRatio,
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "active_ratio_anim"
    )
    val activePercent = (activeRatio * 100f).toInt()

    BentoCard(
        shape = RoundedCornerShape(28.dp),
        containerColor = MuseColors.YellowBg,
        borderColor = MuseColors.YellowSoft,
        borderWidth = 1.dp,
        shadowElevation = 0.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 34.dp, y = (-42).dp)
                    .size(135.dp)
                    .clip(CircleShape)
                    .background(MuseColors.YellowSoft.copy(alpha = 0.72f))
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Ringkasan Sesi Profil",
                        style = MaterialTheme.typography.titleSmall,
                        color = MuseColors.Ink
                    )
                    Surface(
                        shape = CircleShape,
                        color = MuseColors.Ink
                    ) {
                        Text(
                            text = "$activeCount Aktif • $newCount Baru",
                            style = MaterialTheme.typography.labelMedium,
                            color = MuseColors.CanvasBg,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier.size(90.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val strokeWidth = 10.dp.toPx()
                            val diameter = size.minDimension - strokeWidth
                            val topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f)
                            val arcSize = Size(diameter, diameter)

                            drawArc(
                                color = Color.White.copy(alpha = 0.75f),
                                startAngle = 135f,
                                sweepAngle = 270f,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                            )

                            if (animatedRatio > 0f) {
                                drawArc(
                                    brush = Brush.sweepGradient(
                                        colors = listOf(
                                            MuseColors.Teal,
                                            MuseColors.LavenderDeep,
                                            MuseColors.Pink,
                                            MuseColors.Orange,
                                            MuseColors.Teal
                                        )
                                    ),
                                    startAngle = 135f,
                                    sweepAngle = 270f * animatedRatio,
                                    useCenter = false,
                                    topLeft = topLeft,
                                    size = arcSize,
                                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                                )
                            }
                        }

                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "$activePercent%",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 20.sp
                                ),
                                color = MuseColors.Ink
                            )
                            Text(
                                text = "AKTIF",
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 9.sp),
                                color = MuseColors.TextSecondary
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "TOTAL PROFIL TERISOLASI",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 10.sp,
                                letterSpacing = 0.5.sp
                            ),
                            color = MuseColors.YellowInk
                        )
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "$totalAccounts",
                                style = MaterialTheme.typography.displaySmall.copy(fontSize = 36.sp),
                                color = MuseColors.Ink
                            )
                            Text(
                                text = "Akun Muse",
                                style = MaterialTheme.typography.titleSmall,
                                color = MuseColors.TextSecondary,
                                modifier = Modifier.padding(bottom = 5.dp)
                            )
                        }
                        Text(
                            text = "Isolasi penuh cookie, storage & cache per profil",
                            style = MaterialTheme.typography.bodySmall,
                            color = MuseColors.TextSecondary,
                            maxLines = 2
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HeroMiniPillCard(
                        label = "Dibuka",
                        value = "${totalOpens}x",
                        containerColor = MuseColors.PinkBg,
                        borderColor = MuseColors.PinkSoft,
                        valueColor = MuseColors.PinkDeep,
                        modifier = Modifier.weight(1f)
                    )
                    HeroMiniPillCard(
                        label = "Durasi",
                        value = formatCompactDuration(totalDurationSeconds),
                        containerColor = MuseColors.TealBg,
                        borderColor = MuseColors.TealSoft,
                        valueColor = MuseColors.TealInk,
                        modifier = Modifier.weight(1f)
                    )
                    HeroMiniPillCard(
                        label = "Login",
                        value = "$cookieCount/$totalAccounts",
                        containerColor = MuseColors.LavenderBg,
                        borderColor = MuseColors.LavenderSoft,
                        valueColor = MuseColors.LavenderDeep,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroMiniPillCard(
    label: String,
    value: String,
    containerColor: Color,
    borderColor: Color,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                color = MuseColors.TextSecondary,
                maxLines = 1
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeroActivityAndDistributionCard(
    accounts: List<MuseAccount>,
    dailyActivity: List<DailyActivityPoint>
) {
    val weekTotal = remember(dailyActivity) { dailyActivity.sumOf { it.count } }

    BentoCard(
        shape = RoundedCornerShape(28.dp),
        containerColor = MuseColors.Teal,
        borderColor = MuseColors.TealDeep,
        borderWidth = 1.dp,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Aktivitas Sesi 7 Hari",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White
                    )
                    Text(
                        text = "Distribusi pembukaan profil & tren harian",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFD5EFE7)
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = MuseColors.YellowSoft
                ) {
                    Text(
                        text = "$weekTotal sesi",
                        style = MaterialTheme.typography.labelMedium,
                        color = MuseColors.YellowInk,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(CircleShape)
                        .background(MuseColors.TealDeep),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (accounts.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MuseColors.TealSoft.copy(alpha = 0.4f))
                        )
                    } else {
                        accounts.forEach { acc ->
                            val weight = acc.openCount.coerceAtLeast(1).toFloat()
                            val barColor = if (acc.status == AccountStatus.ACTIVE) {
                                acc.accentColor
                            } else {
                                acc.accentColor.copy(alpha = 0.55f)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(weight)
                                    .fillMaxHeight()
                                    .background(barColor)
                            )
                        }
                    }
                }

                if (accounts.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        accounts.take(6).forEach { acc ->
                            Surface(
                                shape = CircleShape,
                                color = Color.White.copy(alpha = 0.14f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(acc.accentColor)
                                    )
                                    Text(
                                        text = "${acc.label} (${acc.openCount}x)",
                                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ActivitySparklineBars(dailyActivity = dailyActivity)
        }
    }
}

@Composable
private fun ActivitySparklineBars(dailyActivity: List<DailyActivityPoint>) {
    val maxCount = dailyActivity.maxOfOrNull { it.count }?.coerceAtLeast(1) ?: 1
    val barPalette = listOf(
        MuseColors.Pink,
        MuseColors.Yellow,
        MuseColors.LavenderDeep,
        MuseColors.Orange,
        MuseColors.Teal,
        MuseColors.Pink,
        MuseColors.TealDeep
    )

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MuseColors.SurfaceWhite,
        border = BorderStroke(1.dp, MuseColors.BorderSubtle)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            dailyActivity.forEachIndexed { index, point ->
                val isToday = index == dailyActivity.lastIndex
                val fraction = if (point.count == 0) 0.12f else (point.count.toFloat() / maxCount).coerceIn(0.22f, 1f)
                val animatedHeight by animateFloatAsState(
                    targetValue = fraction,
                    animationSpec = tween(durationMillis = 450, easing = FastOutSlowInEasing),
                    label = "bar_height_$index"
                )
                val activeColor = if (isToday) MuseColors.Teal else barPalette[index % barPalette.size]
                val barColor = if (point.count == 0) MuseColors.SurfaceSand else activeColor

                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = if (point.count > 0) "${point.count}" else "·",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                        color = if (point.count > 0) MuseColors.Ink else MuseColors.TextMuted
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.56f)
                                .fillMaxHeight(animatedHeight)
                                .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 3.dp, bottomEnd = 3.dp))
                                .background(barColor)
                        )
                    }
                    Text(
                        text = point.dayLabel,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontSize = 10.sp,
                            fontWeight = if (isToday) FontWeight.ExtraBold else FontWeight.SemiBold
                        ),
                        color = if (isToday) MuseColors.TealInk else MuseColors.TextSecondary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun TelemetryKpiGrid(
    telemetry: HomeTelemetry,
    onProbeClick: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val heapRatio = (telemetry.appHeapUsedMb.toFloat() / telemetry.appHeapMaxMb.coerceAtLeast(1)).coerceIn(0.06f, 1f)
            TelemetryTile(
                icon = Icons.Rounded.Memory,
                title = "MEMORI & HEAP",
                mainValue = "${telemetry.appHeapUsedMb}/${telemetry.appHeapMaxMb} MB",
                subValue = String.format(
                    Locale.US,
                    "RAM %.1f/%.1f GB (%d%%)",
                    telemetry.deviceRamUsedGb,
                    telemetry.deviceRamTotalGb,
                    telemetry.deviceRamPercent
                ),
                containerColor = MuseColors.PinkBg,
                borderColor = MuseColors.PinkSoft,
                accentColor = MuseColors.PinkDeep,
                barColor = MuseColors.Pink,
                progress = heapRatio,
                modifier = Modifier.weight(1f)
            )

            val storageRatio = (telemetry.profileStorageBytes.toFloat() / (256f * 1024f * 1024f)).coerceIn(0.08f, 1f)
            TelemetryTile(
                icon = Icons.Rounded.Storage,
                title = "DATA PROFIL",
                mainValue = formatBytes(telemetry.profileStorageBytes),
                subValue = String.format(Locale.US, "Bebas %.1f GB", telemetry.deviceFreeGb),
                containerColor = MuseColors.TealBg,
                borderColor = MuseColors.TealSoft,
                accentColor = MuseColors.TealInk,
                barColor = MuseColors.Teal,
                progress = storageRatio,
                modifier = Modifier.weight(1f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val shortVersion = telemetry.webViewVersion.split(".").take(2).joinToString(".")
            TelemetryTile(
                icon = Icons.Rounded.Web,
                title = "ENGINE WEBVIEW",
                mainValue = "v$shortVersion",
                subValue = if (telemetry.multiProfileSupported) {
                    "Multi-Profile • ${telemetry.warmWebViewCount} RAM"
                } else {
                    "Fallback Mode"
                },
                containerColor = MuseColors.LavenderBg,
                borderColor = MuseColors.LavenderSoft,
                accentColor = MuseColors.LavenderDeep,
                barColor = MuseColors.LavenderDeep,
                progress = if (telemetry.multiProfileSupported) 1f else 0.4f,
                modifier = Modifier.weight(1f)
            )

            val (probeLabel, probeBg, probeBorder, probeText, probeBar, probeProgress) = when {
                telemetry.isProbing -> ProbeUiState(
                    "Menguji...", MuseColors.YellowBg, MuseColors.YellowSoft, MuseColors.YellowInk, MuseColors.Yellow, 0.5f
                )
                telemetry.museOnline == true -> {
                    val ms = telemetry.museLatencyMs ?: 0L
                    ProbeUiState(
                        "${ms} ms", MuseColors.OrangeBg, MuseColors.OrangeSoft, MuseColors.OrangeInk, MuseColors.Orange, (1f - (ms / 1500f)).coerceIn(0.25f, 1f)
                    )
                }
                telemetry.museOnline == false -> ProbeUiState(
                    "Offline", MuseColors.PinkBg, MuseColors.PinkSoft, MuseColors.DangerInk, MuseColors.DangerRed, 0.18f
                )
                else -> ProbeUiState(
                    "-- ms", MuseColors.SurfaceWhite, MuseColors.BorderSubtle, MuseColors.TextSecondary, MuseColors.Teal, 0.12f
                )
            }

            TelemetryTile(
                icon = Icons.Rounded.Language,
                title = "PROBE MUSE.AI",
                mainValue = probeLabel,
                subValue = when {
                    telemetry.isProbing -> "TLS / HEAD check..."
                    telemetry.museOnline == true -> "HTTPS ${telemetry.museHttpStatus ?: 200} • Ketuk uji"
                    telemetry.museOnline == false -> "Gagal • Ketuk ulang"
                    else -> "Ketuk untuk uji"
                },
                containerColor = probeBg,
                borderColor = probeBorder,
                accentColor = probeText,
                barColor = probeBar,
                progress = probeProgress,
                onClick = onProbeClick,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

private data class ProbeUiState(
    val label: String,
    val bg: Color,
    val border: Color,
    val text: Color,
    val bar: Color,
    val progress: Float
)

@Composable
private fun TelemetryTile(
    icon: ImageVector,
    title: String,
    mainValue: String,
    subValue: String,
    containerColor: Color,
    borderColor: Color,
    accentColor: Color,
    barColor: Color,
    progress: Float,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 450, easing = FastOutSlowInEasing),
        label = "tile_progress_$title"
    )

    BentoCard(
        modifier = modifier,
        shape = RoundedCornerShape(22.dp),
        containerColor = containerColor,
        borderColor = borderColor,
        borderWidth = 1.dp,
        shadowElevation = 0.dp,
        onClick = onClick
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 10.sp,
                        letterSpacing = 0.5.sp
                    ),
                    color = accentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color.White.copy(alpha = 0.85f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            Text(
                text = mainValue,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold
                ),
                color = MuseColors.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.78f))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedProgress)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(barColor)
                )
            }

            Text(
                text = subValue,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                color = MuseColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun AccountOpsSummaryCard(
    accounts: List<MuseAccount>
) {
    val liveCount = remember(accounts) {
        accounts.count { it.vmState?.trim()?.lowercase() in listOf("live", "running", "active") }
    }
    val expiredCount = remember(accounts) { accounts.count { it.sessionExpired } }
    val totalUnread = remember(accounts) { accounts.sumOf { it.unreadCount } }
    val totalApprovals = remember(accounts) { accounts.sumOf { it.pendingApprovalsCount } }
    // 1.3.7-bos telemetry honesty: vmState is only populated by
    // the session observer; blank on every worker means "not
    // detected yet", NOT "0 live" (live bug: VM Live 0/2 while
    // both sessions were active).
    val vmDetectedCount = remember(accounts) {
        accounts.count { !it.vmState.isNullOrBlank() }
    }
    val vmDetected = vmDetectedCount > 0
    val accountsWithTasks = remember(accounts) { accounts.filter { it.scheduledTasks.isNotEmpty() } }

    BentoCard(
        shape = RoundedCornerShape(24.dp),
        containerColor = MuseColors.SurfaceWhite,
        borderColor = MuseColors.BorderSubtle,
        borderWidth = 1.dp,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "MUSE OPS • STATUS AKUN",
                        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.6.sp),
                        color = MuseColors.TealInk
                    )
                    Text(
                        text = "VM, pesan masuk & approval",
                        style = MaterialTheme.typography.titleMedium,
                        color = MuseColors.Ink
                    )
                }
                if (expiredCount > 0) {
                    Surface(shape = CircleShape, color = MuseColors.DangerRed.copy(alpha = 0.14f)) {
                        Text(
                            text = "$expiredCount expired",
                            style = MaterialTheme.typography.labelMedium,
                            color = MuseColors.DangerInk,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HeaderMetaPill(
                    label = "VM Live",
                    value = when {
                        !vmDetected -> "Belum terdeteksi"
                        vmDetectedCount < accounts.size ->
                            "$liveCount/$vmDetectedCount terdeteksi"
                        else -> "$liveCount/${accounts.size}"
                    },
                    valueBg = MuseColors.TealBg,
                    valueColor = MuseColors.TealInk,
                    modifier = Modifier.weight(1f)
                )
                HeaderMetaPill(
                    label = "Unread terdeteksi",
                    value = "$totalUnread",
                    valueBg = if (totalUnread > 0) MuseColors.PinkSoft else MuseColors.SurfaceSand,
                    valueColor = if (totalUnread > 0) MuseColors.PinkDeep else MuseColors.Ink,
                    modifier = Modifier.weight(1f)
                )
                HeaderMetaPill(
                    label = "Approval terdeteksi",
                    value = "$totalApprovals",
                    valueBg = if (totalApprovals > 0) MuseColors.YellowBg else MuseColors.SurfaceSand,
                    valueColor = if (totalApprovals > 0) MuseColors.YellowInk else MuseColors.Ink,
                    modifier = Modifier.weight(1f)
                )
            }

            Text(
                text = "JADWAL TUGAS TERKIRIM",
                style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.5.sp, fontSize = 10.sp),
                color = MuseColors.TextMuted
            )

            if (accountsWithTasks.isEmpty()) {
                Text(
                    text = "Belum ada tugas terjadwal terdeteksi dari akun Muse.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MuseColors.TextSecondary
                )
            } else {
                accountsWithTasks.forEach { account ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MuseColors.CanvasBg.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(account.accentColor)
                                )
                                Text(
                                    text = account.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MuseColors.Ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Surface(shape = CircleShape, color = MuseColors.TealBg) {
                                    Text(
                                        text = "${account.scheduledTasks.size}",
                                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                                        color = MuseColors.TealInk,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            account.scheduledTasks.forEach { task ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(4.dp)
                                            .clip(CircleShape)
                                            .background(MuseColors.TextMuted)
                                    )
                                    Text(
                                        text = task,
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                        color = MuseColors.TextSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountQuotaSummaryCard(
    accounts: List<MuseAccount>
) {
    val syncedAccounts = remember(accounts) { accounts.filter { it.usageQuota != null } }

    BentoCard(
        shape = RoundedCornerShape(24.dp),
        containerColor = MuseColors.SurfaceWhite,
        borderColor = MuseColors.BorderSubtle,
        borderWidth = 1.dp,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "KUOTA TOKEN MUSE.AI",
                        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.6.sp),
                        color = MuseColors.TealInk
                    )
                    Text(
                        text = "Weekly & Additional Tokens",
                        style = MaterialTheme.typography.titleMedium,
                        color = MuseColors.Ink
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = MuseColors.TealBg
                ) {
                    Text(
                        text = "${syncedAccounts.size}/${accounts.size} sync",
                        style = MaterialTheme.typography.labelMedium,
                        color = MuseColors.TealInk,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            if (syncedAccounts.isEmpty()) {
                Text(
                    text = "Belum ada kuota tersinkron. Buka akun yang sudah login di muse.ai — kuota Weekly & Additional tokens akan terbaca otomatis di latar belakang.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MuseColors.TextSecondary
                )
            } else {
                syncedAccounts.forEach { account ->
                    val quota = account.usageQuota ?: return@forEach
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MuseColors.CanvasBg.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = account.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MuseColors.Ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = quota.planName.ifEmpty { "Muse" },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MuseColors.TealInk
                                )
                            }
                            val weeklySummary = quota.weeklyUsedPercent?.let { pct ->
                                val reset = if (quota.weeklyResetText.isNotEmpty()) " (reset ${quota.weeklyResetText})" else ""
                                "Weekly: $pct% used$reset"
                            } ?: "Weekly: -"
                            val extraSummary = buildString {
                                append("Extra: ")
                                if (quota.additionalUsedPercent != null) {
                                    append("${quota.additionalUsedPercent}% used")
                                } else {
                                    append("-")
                                }
                                if (quota.additionalLeftText.isNotEmpty()) {
                                    append(" • ${quota.additionalLeftText}")
                                }
                            }
                            Text(
                                text = "$weeklySummary  |  $extraSummary",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                color = MuseColors.TextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
