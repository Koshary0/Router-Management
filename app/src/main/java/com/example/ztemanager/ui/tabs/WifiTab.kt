package com.example.ztemanager.ui.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ztemanager.network.WifiSettings
import com.example.ztemanager.ui.components.StudioButton
import com.example.ztemanager.ui.components.StudioCard
import com.example.ztemanager.ui.components.StudioInputLabel
import com.example.ztemanager.ui.components.StudioTextField
import com.example.ztemanager.ui.theme.Accent
import com.example.ztemanager.ui.theme.BorderColor
import com.example.ztemanager.ui.theme.StatusDnd
import com.example.ztemanager.ui.theme.Surface2
import com.example.ztemanager.ui.theme.TextMain
import com.example.ztemanager.ui.theme.TextMuted

// ======================= Tab 3: Wi-Fi =======================
@Composable
fun WifiTab(
    isConnected: Boolean,
    settings: WifiSettings?,
    ssidInput: String,
    onSsidChange: (String) -> Unit,
    hideSsid: Boolean,
    onHideChange: (Boolean) -> Unit,
    newPassword: String,
    onPasswordChange: (String) -> Unit,
    selectedMode: String?,
    onModeSelected: (String) -> Unit,
    selectedBandWidth: String?,
    onBandWidthSelected: (String) -> Unit,
    selectedTxPower: String?,
    onTxPowerSelected: (String) -> Unit,
    blockedMacs: List<String>,
    macFilterEnabled: Boolean?,
    onRefresh: () -> Unit,
    onSaveSsid: () -> Unit,
    onSavePassword: () -> Unit,
    onApplyAdvanced: () -> Unit,
    onPreset: (Int) -> Unit,
    onRefreshBlocked: () -> Unit,
    onUnblock: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 105.dp),
        verticalArrangement = Arrangement.spacedBy(15.dp)
    ) {
        // ---------- (a) Network / SSID ----------
        StudioCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Wi-Fi Network", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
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
            Spacer(Modifier.height(12.dp))
            if (settings == null) {
                Text(
                    text = if (isConnected) "Tap Refresh to read the current Wi-Fi settings from the router."
                    else "Connect to the router first, then read the Wi-Fi settings.",
                    color = TextMuted,
                    fontSize = 13.sp,
                    lineHeight = 20.sp
                )
            } else {
                StudioInputLabel("SSID (NETWORK NAME)")
                StudioTextField(value = ssidInput, onValueChange = onSsidChange, placeholder = "Network name")
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Hide SSID", color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text("Hidden networks do not broadcast their name.", color = TextMuted, fontSize = 11.sp)
                    }
                    Switch(
                        checked = hideSsid,
                        onCheckedChange = onHideChange,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = TextMain,
                            checkedTrackColor = Accent,
                            uncheckedThumbColor = TextMuted,
                            uncheckedTrackColor = Surface2
                        )
                    )
                }
                Spacer(Modifier.height(14.dp))
                StudioButton(text = "Save Network Settings", bgColor = Accent, onClick = onSaveSsid)
            }
        }

        // ---------- (b) Security / password ----------
        StudioCard {
            Text("Wi-Fi Security", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Current security mode: ${settings?.securityMode ?: "--"}. " +
                    "The current password is never shown. Type a new one to change it, " +
                    "or leave the field blank to keep it unchanged.",
                color = TextMuted,
                fontSize = 12.sp,
                lineHeight = 19.sp
            )
            Spacer(Modifier.height(12.dp))
            StudioInputLabel("NEW WI-FI PASSWORD")
            StudioTextField(
                value = newPassword,
                onValueChange = onPasswordChange,
                placeholder = "Leave blank = unchanged",
                isPassword = true
            )
            Spacer(Modifier.height(14.dp))
            StudioButton(
                text = "Save Password",
                bgColor = Accent,
                onClick = onSavePassword
            )
        }

        // ---------- (c) Wi-Fi speed control ----------
        StudioCard {
            Text("Wi-Fi Speed Control", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(
                text = "This router exposes no verified per-device rate limit page, so speed is " +
                    "influenced via WLAN mode, channel width and transmit power. A wider channel " +
                    "and a faster mode raise the ceiling; Eco settings lower power use and range. " +
                    "Nothing here can exceed the speed of your DSL line itself.",
                color = TextMuted,
                fontSize = 12.sp,
                lineHeight = 19.sp
            )
            Spacer(Modifier.height(14.dp))

            if (settings != null && settings.modeOptions.isNotEmpty()) {
                StudioInputLabel("WLAN MODE")
                OptionChips(
                    options = settings.modeOptions,
                    selected = selectedMode,
                    onSelected = onModeSelected
                )
                Spacer(Modifier.height(12.dp))
            } else if (settings != null) {
                Text("WLAN mode: ${settings.wlanMode ?: "--"}", color = TextMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(12.dp))
            }

            if (settings != null && settings.bandWidthOptions.isNotEmpty()) {
                StudioInputLabel("CHANNEL WIDTH")
                OptionChips(
                    options = settings.bandWidthOptions,
                    selected = selectedBandWidth,
                    onSelected = onBandWidthSelected
                )
                Spacer(Modifier.height(12.dp))
            } else if (settings != null) {
                Text("Channel width: ${settings.bandWidth ?: "--"}", color = TextMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(12.dp))
            }

            if (settings != null && settings.txPowerOptions.isNotEmpty()) {
                StudioInputLabel("TRANSMIT POWER")
                OptionChips(
                    options = settings.txPowerOptions,
                    selected = selectedTxPower,
                    onSelected = onTxPowerSelected
                )
                Spacer(Modifier.height(12.dp))
            } else if (settings?.txPower?.toFloatOrNull() != null) {
                StudioInputLabel("TRANSMIT POWER (%)")
                var sliderValue by remember(settings?.txPower) {
                    mutableFloatStateOf(settings?.txPower?.toFloatOrNull() ?: 100f)
                }
                Slider(
                    value = sliderValue,
                    onValueChange = { sliderValue = it },
                    onValueChangeFinished = { onTxPowerSelected(sliderValue.toInt().toString()) },
                    valueRange = 0f..100f,
                    steps = 19,
                    colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Surface2)
                )
                Text("${sliderValue.toInt()}%", color = TextMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(12.dp))
            } else if (settings != null) {
                Text("Transmit power: ${settings.txPower ?: "--"}", color = TextMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(12.dp))
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StudioButton(text = "Eco", bgColor = Surface2, modifier = Modifier.weight(1f), onClick = { onPreset(0) })
                StudioButton(text = "Low", bgColor = Surface2, modifier = Modifier.weight(1f), onClick = { onPreset(1) })
                StudioButton(text = "Medium", bgColor = Surface2, modifier = Modifier.weight(1f), onClick = { onPreset(2) })
                StudioButton(text = "Max", bgColor = Accent, modifier = Modifier.weight(1f), onClick = { onPreset(3) })
            }
            Spacer(Modifier.height(10.dp))
            StudioButton(text = "Apply Speed Settings", bgColor = Accent, onClick = onApplyAdvanced)
        }

        // ---------- (d) Blocked MACs ----------
        StudioCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Blocked MACs", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = "Filter: ${when (macFilterEnabled) { true -> "Enabled"; false -> "Disabled"; null -> "Unknown" }} - ${blockedMacs.size} rule(s)",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }
                IconButton(
                    onClick = onRefreshBlocked,
                    enabled = isConnected,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surface2)
                        .border(1.dp, BorderColor, RoundedCornerShape(12.dp))
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh blocked list", tint = if (isConnected) Accent else TextMuted)
                }
            }
            Spacer(Modifier.height(10.dp))
            if (blockedMacs.isEmpty()) {
                Text("No MAC filter rules found on the router.", color = TextMuted, fontSize = 13.sp)
            } else {
                blockedMacs.forEach { mac ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = mac,
                            color = TextMain,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f)
                        )
                        StudioButton(
                            text = "Unblock",
                            bgColor = StatusDnd,
                            modifier = Modifier.weight(0.45f),
                            onClick = { onUnblock(mac) }
                        )
                    }
                }
            }
        }
    }
}

/** Single-select chip row backed by the router's own select options. */
@Composable
private fun OptionChips(
    options: List<Pair<String, String>>,
    selected: String?,
    onSelected: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (isSelected) Accent else Surface2)
                    .border(1.dp, if (isSelected) Accent else BorderColor, RoundedCornerShape(20.dp))
                    .clickable { onSelected(value) }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    text = label.ifBlank { value },
                    color = TextMain,
                    fontSize = 12.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                )
            }
        }
    }
}
