package com.example.ztemanager.ui.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ztemanager.network.DslStats
import com.example.ztemanager.ui.components.OverlayBlocker
import com.example.ztemanager.ui.components.StatCell
import com.example.ztemanager.ui.components.StudioButton
import com.example.ztemanager.ui.components.StudioCard
import com.example.ztemanager.ui.theme.Accent
import com.example.ztemanager.ui.theme.BgBase
import com.example.ztemanager.ui.theme.BorderColor
import com.example.ztemanager.ui.theme.StatusIdle
import com.example.ztemanager.ui.theme.StatusOffline
import com.example.ztemanager.ui.theme.StatusOnline
import com.example.ztemanager.ui.theme.Surface1
import com.example.ztemanager.ui.theme.Surface2
import com.example.ztemanager.ui.theme.TextMain
import com.example.ztemanager.ui.theme.TextMuted

// ======================= Tab 1: Router Status =======================
@Composable
fun StatusTab(
    isConnected: Boolean,
    routerIp: String,
    uptimeBadge: String,
    stats: DslStats,
    onRefresh: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 105.dp),
        verticalArrangement = Arrangement.spacedBy(15.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Brush.verticalGradient(listOf(Surface2, Surface1)))
                .border(1.dp, BorderColor, RoundedCornerShape(18.dp))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 26.dp, horizontal = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(contentAlignment = Alignment.BottomEnd) {
                    Box(
                        modifier = Modifier
                            .size(92.dp)
                            .clip(CircleShape)
                            .background(BgBase)
                            .border(4.dp, Surface1, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Home,
                            contentDescription = null,
                            tint = if (isConnected) Accent else TextMuted,
                            modifier = Modifier.size(44.dp)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(if (isConnected) StatusOnline else StatusOffline)
                            .border(4.dp, Surface1, CircleShape)
                    )
                }

                Spacer(Modifier.height(14.dp))
                Text(
                    text = if (isConnected) "ZXHN H108N V2.5" else "Disconnected",
                    color = TextMain,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(BgBase)
                        .padding(horizontal = 14.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "GW: $routerIp",
                        color = TextMuted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                if (isConnected) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(StatusOnline.copy(alpha = 0.15f))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Rounded.CheckCircle, null, tint = StatusOnline, modifier = Modifier.size(14.dp))
                        Text(uptimeBadge, color = StatusOnline, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (!isConnected) {
                OverlayBlocker("Connect to router first")
            }
        }

        Box(modifier = Modifier.fillMaxWidth()) {
            StudioCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("DSL Line Telemetry", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = stats.status,
                        color = if (isConnected) StatusOnline else TextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(Modifier.height(14.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatCell("DOWNSTREAM", "${stats.downRateKbps} Kbps", Accent, Modifier.weight(1f))
                    StatCell("UPSTREAM", "${stats.upRateKbps} Kbps", StatusOnline, Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatCell("DOWN SNR", stats.downSnrDb, StatusIdle, Modifier.weight(1f))
                    StatCell("UP SNR", stats.upSnrDb, StatusIdle, Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatCell("MAX DOWN RATE", "${stats.maxDownKbps} Kbps", TextMain, Modifier.weight(1f))
                    StatCell("DOWN ATTENUATION", stats.downAttnDb, TextMuted, Modifier.weight(1f))
                }
                if (stats.modulation != "--" || stats.crcErrors != "--") {
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (stats.modulation != "--") {
                            StatCell("MODULATION", stats.modulation, TextMain, Modifier.weight(1f))
                        }
                        if (stats.crcErrors != "--") {
                            StatCell("CRC ERRORS (UP/DOWN)", stats.crcErrors, StatusIdle, Modifier.weight(1f))
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                StudioButton(text = "Refresh Telemetry", bgColor = Accent, onClick = onRefresh)
            }

            if (!isConnected) {
                OverlayBlocker("Requires Connection")
            }
        }
    }
}
