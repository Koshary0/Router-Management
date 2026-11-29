package com.example.ztemanager.ui.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ztemanager.network.LogType
import com.example.ztemanager.ui.TerminalEntry
import com.example.ztemanager.ui.components.StudioButton
import com.example.ztemanager.ui.theme.Surface2
import com.example.ztemanager.ui.theme.TermAct
import com.example.ztemanager.ui.theme.TermErr
import com.example.ztemanager.ui.theme.TermOk
import com.example.ztemanager.ui.theme.TermSys
import com.example.ztemanager.ui.theme.TermTime
import com.example.ztemanager.ui.theme.TermWarn
import com.example.ztemanager.ui.theme.TerminalBg
import com.example.ztemanager.ui.theme.TerminalBorder

// ======================= Tab 4: Terminal =======================
@Composable
fun TerminalTab(
    logs: List<TerminalEntry>,
    onClear: () -> Unit,
    onDumpKeys: () -> Unit,
    onExport: () -> Unit
) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.animateScrollToItem(logs.size - 1)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 105.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StudioButton(
                text = "Dump DSL Keys",
                bgColor = Surface2,
                modifier = Modifier.weight(1f),
                onClick = onDumpKeys
            )
            StudioButton(
                text = "Clear Log",
                bgColor = Surface2,
                modifier = Modifier.weight(0.6f),
                onClick = onClear
            )
        }

        StudioButton(
            text = "Export Router HTML",
            bgColor = Surface2,
            onClick = onExport
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(TerminalBg)
                .border(1.dp, TerminalBorder, RoundedCornerShape(16.dp))
                .padding(14.dp)
        ) {
            if (logs.isEmpty()) {
                Text(
                    text = "[READY] Standby for router API commands...",
                    color = TermTime,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            } else {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(logs) { entry ->
                        val msgColor = when (entry.type) {
                            LogType.SYS -> TermSys
                            LogType.OK -> TermOk
                            LogType.ERR -> TermErr
                            LogType.WARN -> TermWarn
                            LogType.ACT -> TermAct
                        }
                        Row {
                            Text(
                                text = "[${entry.time}] ",
                                color = TermTime,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            )
                            Text(
                                text = entry.text,
                                color = msgColor,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = if (entry.type == LogType.ERR) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }
    }
}
