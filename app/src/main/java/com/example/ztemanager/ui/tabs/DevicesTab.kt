package com.example.ztemanager.ui.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.ztemanager.network.ConnectedDevice
import com.example.ztemanager.ui.components.StudioButton
import com.example.ztemanager.ui.components.StudioCard
import com.example.ztemanager.ui.theme.Accent
import com.example.ztemanager.ui.theme.BgBase
import com.example.ztemanager.ui.theme.BorderColor
import com.example.ztemanager.ui.theme.StatusDnd
import com.example.ztemanager.ui.theme.StatusIdle
import com.example.ztemanager.ui.theme.StatusOnline
import com.example.ztemanager.ui.theme.Surface1
import com.example.ztemanager.ui.theme.Surface2
import com.example.ztemanager.ui.theme.TextMain
import com.example.ztemanager.ui.theme.TextMuted

// ======================= Tab 2: Connected Devices =======================
@Composable
fun DevicesTab(
    isConnected: Boolean,
    devices: List<ConnectedDevice>,
    onRefresh: () -> Unit,
    onSelectDevice: (ConnectedDevice) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 105.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        StudioCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Connected Devices (DHCP)", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text("Active clients: ${devices.size}", color = TextMuted, fontSize = 12.sp)
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = isConnected,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surface2)
                        .border(1.dp, BorderColor, RoundedCornerShape(12.dp))
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = if (isConnected) Accent else TextMuted)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(18.dp))
                .background(Surface1)
                .border(1.dp, BorderColor, RoundedCornerShape(18.dp))
        ) {
            if (devices.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (isConnected) "No devices found. Tap Refresh." else "Connect to router to scan devices.",
                        color = TextMuted,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(devices) { device ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectDevice(device) }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(Surface2),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.Phone, null, tint = Accent, modifier = Modifier.size(20.dp))
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(device.hostName, color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    text = "${device.ipAddress}  •  ${device.macAddress}",
                                    color = TextMuted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Icon(Icons.Rounded.MoreVert, null, tint = TextMuted, modifier = Modifier.size(18.dp))
                        }
                        HorizontalDivider(color = BorderColor, thickness = 1.dp)
                    }
                }
            }
        }
    }
}

// ======================= Device Action Modal =======================
@Composable
fun DeviceActionModal(
    device: ConnectedDevice,
    onDismiss: () -> Unit,
    onBlock: () -> Unit,
    onKick: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        StudioCard(cornerRadius = 24.dp) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(74.dp)
                        .clip(CircleShape)
                        .background(BgBase)
                        .border(3.dp, Accent, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Phone, null, tint = Accent, modifier = Modifier.size(34.dp))
                }
                Spacer(Modifier.height(10.dp))
                Text(device.hostName, color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(
                    device.macAddress,
                    color = TextMuted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )

                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(BgBase)
                        .border(1.dp, BorderColor, RoundedCornerShape(12.dp))
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("IP ADDRESS", color = TextMuted, fontSize = 10.sp)
                        Text(device.ipAddress, color = TextMain, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("LEASE TIME", color = TextMuted, fontSize = 10.sp)
                        Text(device.leaseTime, color = StatusOnline, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                    }
                }

                Spacer(Modifier.height(16.dp))
                StudioButton(text = "Kick (8s)", bgColor = StatusIdle, onClick = onKick)
                Spacer(Modifier.height(8.dp))
                StudioButton(text = "Block MAC Address", bgColor = StatusDnd, onClick = onBlock)
                Spacer(Modifier.height(8.dp))
                StudioButton(text = "Close", bgColor = Surface2, onClick = onDismiss)
            }
        }
    }
}
