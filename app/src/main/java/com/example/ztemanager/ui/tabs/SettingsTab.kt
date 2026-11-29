package com.example.ztemanager.ui.tabs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ztemanager.ui.components.StudioButton
import com.example.ztemanager.ui.components.StudioCard
import com.example.ztemanager.ui.components.StudioInputLabel
import com.example.ztemanager.ui.components.StudioTextField
import com.example.ztemanager.ui.theme.Accent
import com.example.ztemanager.ui.theme.StatusDnd
import com.example.ztemanager.ui.theme.TextMain
import com.example.ztemanager.ui.theme.TextMuted

// ======================= Tab 5: Settings =======================
@Composable
fun SettingsTab(
    routerIp: String,
    onIpChange: (String) -> Unit,
    username: String,
    onUserChange: (String) -> Unit,
    password: String,
    onPassChange: (String) -> Unit,
    isConnected: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRebootRequest: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 105.dp),
        verticalArrangement = Arrangement.spacedBy(15.dp)
    ) {
        StudioCard {
            Text("Router Management", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))

            StudioInputLabel("GATEWAY IP")
            StudioTextField(value = routerIp, onValueChange = onIpChange, placeholder = "192.168.1.1")

            Spacer(Modifier.height(12.dp))
            StudioInputLabel("USERNAME")
            StudioTextField(value = username, onValueChange = onUserChange, placeholder = "admin")

            Spacer(Modifier.height(12.dp))
            StudioInputLabel("PASSWORD")
            StudioTextField(
                value = password,
                onValueChange = onPassChange,
                placeholder = "Router admin password",
                isPassword = true
            )

            Spacer(Modifier.height(16.dp))
            if (!isConnected) {
                StudioButton(text = "Connect Selected", bgColor = Accent, onClick = onConnect)
            } else {
                StudioButton(text = "Terminate Session", bgColor = StatusDnd, onClick = onDisconnect)
            }
        }

        StudioCard {
            Text("System Status", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Text(
                text = "• Connection: ${if (isConnected) "Online & Connected" else "Offline"}\n" +
                        "• Target Model: ZXHN H108N V2.5\n" +
                        "• TLS Engine: BouncyCastle TLS 1.0 Native\n" +
                        "• Wi-Fi Binding: Enabled",
                color = TextMuted,
                fontSize = 12.sp,
                lineHeight = 22.sp
            )

            if (isConnected) {
                Spacer(Modifier.height(16.dp))
                OutlinedButton(
                    onClick = onRebootRequest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, StatusDnd),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDnd)
                ) {
                    Icon(Icons.Rounded.Warning, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Reboot Router", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
