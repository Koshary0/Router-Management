package com.example.ztemanager.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ztemanager.ui.components.FloatingBottomNav
import com.example.ztemanager.ui.components.StudioButton
import com.example.ztemanager.ui.components.StudioCard
import com.example.ztemanager.ui.tabs.DeviceActionModal
import com.example.ztemanager.ui.tabs.DevicesTab
import com.example.ztemanager.ui.tabs.SettingsTab
import com.example.ztemanager.ui.tabs.StatusTab
import com.example.ztemanager.ui.tabs.TerminalTab
import com.example.ztemanager.ui.tabs.WifiTab
import com.example.ztemanager.ui.theme.Accent
import com.example.ztemanager.ui.theme.BgBase
import com.example.ztemanager.ui.theme.StatusDnd
import com.example.ztemanager.ui.theme.Surface2
import com.example.ztemanager.ui.theme.TextMain
import com.example.ztemanager.ui.theme.TextMuted

/**
 * Root composable: hosts the five tabs, the floating bottom navigation, the
 * global loading overlay and the device / reboot dialogs. All state and
 * actions live in [RouterViewModel].
 */
@Composable
fun RouterStudioApp(viewModel: RouterViewModel = viewModel()) {
    val context = LocalContext.current

    // Router HTML export: the ViewModel prepares the text, then the system
    // file picker lets the user choose where zte_h108n_dump.txt is saved.
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val text = viewModel.pendingExportText
        var ok = false
        if (uri != null && text != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                }
                ok = true
            } catch (_: Exception) {
                ok = false
            }
        }
        viewModel.onExportWritten(ok)
    }

    LaunchedEffect(viewModel.pendingExportText) {
        if (viewModel.pendingExportText != null) {
            exportLauncher.launch("zte_h108n_dump.txt")
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgBase)
            .systemBarsPadding()
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 18.dp, vertical = 14.dp)
        ) {
            when (viewModel.activeTab) {
                0 -> StatusTab(
                    isConnected = viewModel.isConnected,
                    routerIp = viewModel.routerIp,
                    uptimeBadge = viewModel.formatSessionTime(viewModel.sessionSeconds),
                    stats = viewModel.dslStats,
                    onRefresh = { viewModel.refreshDsl() }
                )
                1 -> DevicesTab(
                    isConnected = viewModel.isConnected,
                    devices = viewModel.devices,
                    onRefresh = { viewModel.refreshDevices() },
                    onSelectDevice = { viewModel.onSelectDevice(it) }
                )
                2 -> WifiTab(
                    isConnected = viewModel.isConnected,
                    settings = viewModel.wifiSettings,
                    ssidInput = viewModel.wifiSsidInput,
                    onSsidChange = { viewModel.wifiSsidInput = it },
                    hideSsid = viewModel.wifiHideSsid,
                    onHideChange = { viewModel.wifiHideSsid = it },
                    newPassword = viewModel.wifiNewPassword,
                    onPasswordChange = { viewModel.wifiNewPassword = it },
                    selectedMode = viewModel.selectedMode,
                    onModeSelected = { viewModel.selectedMode = it },
                    selectedBandWidth = viewModel.selectedBandWidth,
                    onBandWidthSelected = { viewModel.selectedBandWidth = it },
                    selectedTxPower = viewModel.selectedTxPower,
                    onTxPowerSelected = { viewModel.selectedTxPower = it },
                    selectedChannel = viewModel.selectedChannel,
                    onChannelSelected = { viewModel.selectedChannel = it },
                    blockedMacs = viewModel.blockedMacs,
                    aclPolicy = viewModel.macFilterPolicy,
                    onRefresh = { viewModel.refreshWifi() },
                    onSaveSsid = { viewModel.saveSsid() },
                    onSavePassword = { viewModel.saveWifiPassword() },
                    onApplyAdvanced = { viewModel.applyWifiAdvanced() },
                    onPreset = { viewModel.applyWifiPreset(it) },
                    onRefreshBlocked = { viewModel.refreshBlocked() },
                    onUnblock = { viewModel.unblock(it) }
                )
                3 -> TerminalTab(
                    logs = viewModel.terminalLogs,
                    onClear = { viewModel.clearLogs() },
                    onDumpKeys = { viewModel.dumpDslKeys() },
                    onExport = { viewModel.prepareExport() }
                )
                4 -> SettingsTab(
                    routerIp = viewModel.routerIp,
                    onIpChange = { viewModel.routerIp = it },
                    username = viewModel.username,
                    onUserChange = { viewModel.username = it },
                    password = viewModel.password,
                    onPassChange = { viewModel.password = it },
                    isConnected = viewModel.isConnected,
                    onConnect = { viewModel.connectAndSync() },
                    onDisconnect = { viewModel.disconnect() },
                    onRebootRequest = { viewModel.onRebootRequest() }
                )
            }
        }

        FloatingBottomNav(
            activeTab = viewModel.activeTab,
            onTabSelected = { viewModel.onTabSelected(it) },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 18.dp)
                .fillMaxWidth(0.92f)
        )

        if (viewModel.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(BgBase.copy(alpha = 0.94f))
                    .clickable(enabled = false) {},
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        color = Accent,
                        trackColor = Surface2,
                        strokeWidth = 4.dp,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = viewModel.loaderMessage,
                        color = TextMuted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }

    viewModel.selectedDevice?.let { dev ->
        DeviceActionModal(
            device = dev,
            onDismiss = { viewModel.dismissDeviceModal() },
            onBlock = { viewModel.blockSelectedDevice() },
            onKick = { viewModel.kickSelectedDevice() }
        )
    }

    if (viewModel.showRebootConfirm) {
        Dialog(onDismissRequest = { viewModel.dismissRebootConfirm() }) {
            StudioCard(cornerRadius = 24.dp) {
                Text("Reboot Router", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Internet connection will drop for about 1 minute while the router restarts.",
                    color = TextMuted,
                    fontSize = 13.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StudioButton(
                        text = "Cancel",
                        bgColor = Surface2,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.dismissRebootConfirm() }
                    )
                    StudioButton(
                        text = "Reboot Now",
                        bgColor = StatusDnd,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.confirmReboot() }
                    )
                }
            }
        }
    }
}
