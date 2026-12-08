package com.museai.container.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SessionsPage(
    accounts: List<MuseAccount>,
    telemetry: HomeTelemetry,
    warmAccountIds: Set<String>,
    cookieAccountIds: Set<String>,
    onRefreshTelemetry: () -> Unit,
    onOpenAccount: (MuseAccount) -> Unit,
    onCloseWarmTab: (MuseAccount) -> Unit,
    onCloseAllWarmTabs: () -> Unit,
    onResetSession: (MuseAccount) -> Unit,
    modifier: Modifier = Modifier
) {
    val warmAccounts = remember(accounts, warmAccountIds) {
        accounts.filter { it.id in warmAccountIds }
    }
    // Cookie count is workers only (Boss excluded from worker counts);
    // the warm list above still shows the Boss tab, which is a real WebView.
    val workers = remember(accounts) { accounts.filter { !it.isBoss } }
    val cookieAccounts = remember(workers, cookieAccountIds) {
        workers.filter { it.id in cookieAccountIds }
    }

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
        item(key = "sessions_header", contentType = "header") {
            MonitorHeaderBlock(
                eyebrow = "MUSE MULTI • RUNTIME",
                title = "Sesi & Memori",
                subtitle = "Kelola tab aktif di RAM & cookie login",
                telemetry = telemetry,
                onRefresh = onRefreshTelemetry
            )
        }

        item(key = "ram_summary", contentType = "summary") {
            BentoCard(
                shape = RoundedCornerShape(24.dp),
                containerColor = MuseColors.LavenderBg,
                borderColor = MuseColors.LavenderSoft,
                shadowElevation = 0.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White.copy(alpha = 0.85f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Memory,
                                    contentDescription = null,
                                    tint = MuseColors.LavenderDeep,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "Tab Aktif di RAM",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MuseColors.Ink
                                )
                                Text(
                                    text = "${warmAccounts.size} WebView terbuka • Heap ${telemetry.appHeapUsedMb}/${telemetry.appHeapMaxMb} MB",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MuseColors.TextSecondary
                                )
                            }
                        }

                        if (warmAccounts.isNotEmpty()) {
                            Surface(
                                onClick = onCloseAllWarmTabs,
                                shape = CircleShape,
                                color = MuseColors.Yellow,
                                border = BorderStroke(1.5.dp, MuseColors.Ink)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CleaningServices,
                                        contentDescription = null,
                                        tint = MuseColors.Ink,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = "Bebaskan",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MuseColors.Ink
                                    )
                                }
                            }
                        }
                    }

                    Text(
                        text = "Menutup tab RAM melepaskan memori WebView tanpa menghapus cookie login akun.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MuseColors.LavenderDeep
                    )
                }
            }
        }

        if (warmAccounts.isEmpty()) {
            item(key = "no_warm", contentType = "empty") {
                BentoCard(
                    shape = RoundedCornerShape(22.dp),
                    containerColor = MuseColors.SurfaceWhite,
                    borderColor = MuseColors.BorderSubtle,
                    shadowElevation = 0.dp
                ) {
                    Text(
                        text = "Belum ada tab WebView yang sedang aktif di RAM.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MuseColors.TextSecondary,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(
                items = warmAccounts,
                key = { "warm_${it.id}" },
                contentType = { "warm_card" }
            ) { account ->
                BentoCard(
                    shape = RoundedCornerShape(22.dp),
                    containerColor = MuseColors.SurfaceWhite,
                    borderColor = account.accentColor,
                    borderWidth = 1.5.dp,
                    shadowElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(account.accentColor.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = account.initials,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                                color = account.accentColor
                            )
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = account.label,
                                style = MaterialTheme.typography.titleSmall,
                                color = MuseColors.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Warm di RAM • ${formatCompactDuration(account.totalSessionSeconds)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MuseColors.TealInk,
                                maxLines = 1
                            )
                        }

                        Surface(
                            onClick = { onOpenAccount(account) },
                            shape = CircleShape,
                            color = MuseColors.Teal
                        ) {
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = "Buka ${account.label}",
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }

                        Surface(
                            onClick = { onCloseWarmTab(account) },
                            shape = CircleShape,
                            color = MuseColors.PinkBg,
                            border = BorderStroke(1.dp, MuseColors.PinkSoft)
                        ) {
                            Box(
                                modifier = Modifier.size(34.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Tutup tab RAM ${account.label}",
                                    tint = MuseColors.PinkDeep,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "cookie_section_header", contentType = "section_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Cookie Login Tersimpan",
                    style = MaterialTheme.typography.titleMedium,
                    color = MuseColors.Ink
                )
                Surface(
                    shape = CircleShape,
                    color = MuseColors.TealBg
                ) {
                    Text(
                        text = "${cookieAccounts.size}/${workers.size} profil",
                        style = MaterialTheme.typography.labelMedium,
                        color = MuseColors.TealInk,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }

        if (cookieAccounts.isEmpty()) {
            item(key = "no_cookies", contentType = "empty") {
                BentoCard(
                    shape = RoundedCornerShape(22.dp),
                    containerColor = MuseColors.TealBg,
                    borderColor = MuseColors.TealSoft,
                    shadowElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = MuseColors.TealInk,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Belum ada profil yang menyimpan cookie login muse.ai.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MuseColors.TealInk
                        )
                    }
                }
            }
        } else {
            items(
                items = cookieAccounts,
                key = { "cookie_${it.id}" },
                contentType = { "cookie_card" }
            ) { account ->
                BentoCard(
                    shape = RoundedCornerShape(22.dp),
                    containerColor = MuseColors.SurfaceWhite,
                    borderColor = MuseColors.BorderSubtle,
                    shadowElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MuseColors.TealBg),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = MuseColors.TealInk,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = account.label,
                                style = MaterialTheme.typography.titleSmall,
                                color = MuseColors.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${account.openCount}x dibuka • ${account.lastOpenedText}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MuseColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Surface(
                            onClick = { onResetSession(account) },
                            shape = CircleShape,
                            color = MuseColors.OrangeBg,
                            border = BorderStroke(1.dp, MuseColors.OrangeSoft)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = MuseColors.OrangeInk,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = "Reset",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MuseColors.OrangeInk
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "isolation_badge", contentType = "footer_info") {
            BentoCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = MuseColors.TealBg,
                borderColor = MuseColors.TealSoft,
                shadowElevation = 0.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = if (telemetry.multiProfileSupported) {
                            "ProfileStore Multi-Profile Aktif"
                        } else {
                            "Mode WebView Fallback"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MuseColors.TealInk
                    )
                    Text(
                        text = "Engine WebView v${telemetry.webViewVersion} • Total data profil ${formatBytes(telemetry.profileStorageBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MuseColors.TextSecondary
                    )
                }
            }
        }
    }
}
