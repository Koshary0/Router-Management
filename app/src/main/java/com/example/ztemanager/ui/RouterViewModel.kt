package com.example.ztemanager.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ztemanager.data.RouterPreferences
import com.example.ztemanager.network.ConnectedDevice
import com.example.ztemanager.network.DslStats
import com.example.ztemanager.network.LogType
import com.example.ztemanager.network.WifiSettings
import com.example.ztemanager.network.ZteRouterClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One line in the Terminal tab. */
data class TerminalEntry(val time: String, val text: String, val type: LogType)

/**
 * Holds all screen state and router actions for the app, so the composables
 * stay purely declarative. Previously all of this lived inside the
 * RouterStudioApp composable in MainActivity.
 */
class RouterViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = RouterPreferences(application)

    private val routerClient = ZteRouterClient(application) { msg, type ->
        viewModelScope.launch { addLog(msg, type) }
    }

    // ---- Navigation / session state ----
    // Tabs: 0 Router, 1 Devices, 2 Wi-Fi, 3 Terminal, 4 Settings.
    // Starts on Settings (the connect form), as before.
    var activeTab by mutableIntStateOf(4)
        private set
    var isConnected by mutableStateOf(false)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var loaderMessage by mutableStateOf("Connecting to Gateway...")
        private set

    // ---- Connection form (persisted via RouterPreferences) ----
    var routerIp by mutableStateOf(prefs.routerIp)
    var username by mutableStateOf(prefs.username)
    var password by mutableStateOf(prefs.password)

    // ---- Router data ----
    var dslStats by mutableStateOf(DslStats())
        private set
    var devices by mutableStateOf<List<ConnectedDevice>>(emptyList())
        private set
    var selectedDevice by mutableStateOf<ConnectedDevice?>(null)
        private set
    var showRebootConfirm by mutableStateOf(false)
        private set

    // ---- Wi-Fi tab state ----
    var wifiSettings by mutableStateOf<WifiSettings?>(null)
        private set
    var blockedMacs by mutableStateOf<List<String>>(emptyList())
        private set
    var macFilterPolicy by mutableStateOf("Unknown")
        private set
    var wifiSsidInput by mutableStateOf("")
    var wifiHideSsid by mutableStateOf(false)
    var wifiNewPassword by mutableStateOf("")
    var selectedMode by mutableStateOf<String?>(null)
    var selectedBandWidth by mutableStateOf<String?>(null)
    var selectedTxPower by mutableStateOf<String?>(null)
    var selectedChannel by mutableStateOf<String?>(null)

    // ---- Export state (text waiting to be written to a user-picked file) ----
    var pendingExportText by mutableStateOf<String?>(null)
        private set

    // ---- Session timer ----
    var sessionSeconds by mutableLongStateOf(0L)
        private set
    private var sessionJob: Job? = null

    // ---- Terminal (capped so a long session can't grow memory forever) ----
    val terminalLogs = mutableStateListOf<TerminalEntry>()

    fun addLog(msg: String, type: LogType) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        terminalLogs.add(TerminalEntry(time, msg, type))
        while (terminalLogs.size > MAX_LOG_ENTRIES) {
            terminalLogs.removeAt(0)
        }
    }

    fun clearLogs() {
        terminalLogs.clear()
    }

    fun onTabSelected(tab: Int) {
        activeTab = tab
    }

    fun formatSessionTime(sec: Long): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun startSessionTimer() {
        sessionJob?.cancel()
        sessionSeconds = 0L
        sessionJob = viewModelScope.launch {
            while (true) {
                delay(1000)
                sessionSeconds++
            }
        }
    }

    private fun stopSessionTimer() {
        sessionJob?.cancel()
        sessionJob = null
    }

    fun connectAndSync() {
        viewModelScope.launch {
            prefs.saveCredentials(routerIp, username, password)

            isLoading = true
            loaderMessage = "Authenticating with ZXHN H108N V2.5..."
            val ok = routerClient.login(routerIp, username, password)
            if (ok) {
                isConnected = true
                startSessionTimer()
                loaderMessage = "Syncing DSL Telemetry & DHCP..."
                dslStats = routerClient.getDslStats()
                devices = routerClient.getConnectedDevices()
                activeTab = 0
            } else {
                isConnected = false
            }
            isLoading = false
        }
    }

    fun refreshDsl() {
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Refreshing DSL telemetry..."
            dslStats = routerClient.getDslStats()
            isLoading = false
        }
    }

    fun refreshDevices() {
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Scanning connected devices..."
            devices = routerClient.getConnectedDevices()
            isLoading = false
        }
    }

    fun disconnect() {
        routerClient.clearSession()
        isConnected = false
        stopSessionTimer()
        devices = emptyList()
        dslStats = DslStats()
        wifiSettings = null
        blockedMacs = emptyList()
        macFilterPolicy = "Unknown"
        wifiNewPassword = ""
    }

    // ---- Wi-Fi actions ----

    private suspend fun reloadWifi() {
        val settings = routerClient.getWifiSettings()
        wifiSettings = settings
        wifiSsidInput = settings.ssid
        wifiHideSsid = settings.ssidHidden
        selectedMode = settings.standard
        selectedBandWidth = settings.bandWidth
        selectedTxPower = settings.txPower
        selectedChannel = settings.channel
        val blocked = routerClient.getBlockedMacs()
        blockedMacs = blocked.macs
        macFilterPolicy = blocked.aclPolicy
    }

    fun refreshWifi() {
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Reading Wi-Fi settings..."
            reloadWifi()
            isLoading = false
        }
    }

    fun refreshBlocked() {
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Reading MAC filter rules..."
            val blocked = routerClient.getBlockedMacs()
            blockedMacs = blocked.macs
            macFilterPolicy = blocked.aclPolicy
            isLoading = false
        }
    }

    fun saveSsid() {
        val ssid = wifiSsidInput.trim()
        if (ssid.isEmpty()) {
            addLog("SSID IS EMPTY - NOTHING TO SAVE", LogType.WARN)
            return
        }
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Saving SSID..."
            val ok = routerClient.updateSsid(ssid, wifiHideSsid)
            if (ok) reloadWifi()
            isLoading = false
        }
    }

    fun saveWifiPassword() {
        if (wifiNewPassword.isEmpty()) {
            addLog("WI-FI PASSWORD LEFT BLANK - LEAVE IT EMPTY TO KEEP THE CURRENT ONE", LogType.WARN)
            return
        }
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Saving Wi-Fi password..."
            val ok = routerClient.updateWifiPassword(wifiNewPassword)
            wifiNewPassword = ""
            if (ok) reloadWifi()
            isLoading = false
        }
    }

    fun applyWifiAdvanced() {
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Applying Wi-Fi speed settings..."
            val ok = routerClient.applyWifiAdvanced(
                selectedMode, selectedBandWidth, selectedTxPower, selectedChannel
            )
            if (ok) reloadWifi()
            isLoading = false
        }
    }

    /**
     * Speed presets map onto the router's REAL option values (the static
     * select options read from the 11n page). Presets never touch the
     * channel selection.
     * Eco = b / 20Mhz / 20%, Low = g / 20Mhz / 40%,
     * Medium = g,n / 20Mhz / 80%, Max = b,g,n / 40Mhz / 100%.
     */
    fun applyWifiPreset(preset: Int) {
        val settings = wifiSettings ?: return
        fun pick(options: List<String>, preferred: String, fallbackLast: Boolean = false): String? {
            if (options.isEmpty()) return null
            return when {
                preferred in options -> preferred
                fallbackLast -> options.last()
                else -> options.first()
            }
        }
        when (preset) {
            0 -> {
                selectedMode = pick(settings.standardOptions, "b") ?: selectedMode
                selectedBandWidth = pick(settings.bandWidthOptions, "20Mhz") ?: selectedBandWidth
                selectedTxPower = pick(settings.txPowerOptions, "20%") ?: selectedTxPower
            }
            1 -> {
                selectedMode = pick(settings.standardOptions, "g") ?: selectedMode
                selectedBandWidth = pick(settings.bandWidthOptions, "20Mhz") ?: selectedBandWidth
                selectedTxPower = pick(settings.txPowerOptions, "40%") ?: selectedTxPower
            }
            2 -> {
                selectedMode = pick(settings.standardOptions, "g,n") ?: selectedMode
                selectedBandWidth = pick(settings.bandWidthOptions, "20Mhz") ?: selectedBandWidth
                selectedTxPower = pick(settings.txPowerOptions, "80%") ?: selectedTxPower
            }
            else -> {
                selectedMode = pick(settings.standardOptions, "b,g,n", fallbackLast = true) ?: selectedMode
                selectedBandWidth = pick(settings.bandWidthOptions, "40Mhz", fallbackLast = true) ?: selectedBandWidth
                selectedTxPower = pick(settings.txPowerOptions, "100%") ?: selectedTxPower
            }
        }
        applyWifiAdvanced()
    }

    fun unblock(mac: String) {
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Removing MAC rule..."
            val ok = routerClient.unblockMac(mac)
            if (ok) {
                val blocked = routerClient.getBlockedMacs()
                blockedMacs = blocked.macs
                macFilterPolicy = blocked.aclPolicy
            }
            isLoading = false
        }
    }

    fun kickSelectedDevice() {
        val dev = selectedDevice ?: return
        selectedDevice = null
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Kicking device for 5 seconds..."
            routerClient.kickDevice(dev.macAddress)
            isLoading = false
        }
    }

    // ---- Router HTML export ----

    fun prepareExport() {
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Exporting router HTML..."
            pendingExportText = routerClient.exportRouterHtml()
            isLoading = false
        }
    }

    fun onExportWritten(success: Boolean) {
        addLog(
            if (success) "FILE SAVED: zte_h108n_dump.txt" else "EXPORT CANCELLED OR FAILED",
            if (success) LogType.OK else LogType.WARN
        )
        pendingExportText = null
    }

    fun onSelectDevice(device: ConnectedDevice) {
        selectedDevice = device
    }

    fun dismissDeviceModal() {
        selectedDevice = null
    }

    fun blockSelectedDevice() {
        val dev = selectedDevice ?: return
        selectedDevice = null
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Sending MAC filter block rule..."
            val ok = routerClient.blockMacAddress(dev.macAddress)
            if (ok) {
                val blocked = routerClient.getBlockedMacs()
                blockedMacs = blocked.macs
                macFilterPolicy = blocked.aclPolicy
            }
            isLoading = false
        }
    }

    fun onRebootRequest() {
        showRebootConfirm = true
    }

    fun dismissRebootConfirm() {
        showRebootConfirm = false
    }

    fun confirmReboot() {
        showRebootConfirm = false
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Transmitting reboot command..."
            val ok = routerClient.rebootRouter()
            if (ok) {
                isConnected = false
                stopSessionTimer()
            }
            isLoading = false
        }
    }

    fun dumpDslKeys() {
        if (dslStats.rawMap.isEmpty()) {
            addLog("NO CACHED KEYS YET - CONNECT FIRST", LogType.WARN)
        } else {
            addLog("--- RAW DSL KEYS (${dslStats.rawMap.size}) ---", LogType.ACT)
            dslStats.rawMap.entries.take(30).forEach { (k, v) ->
                addLog("$k = $v", LogType.SYS)
            }
        }
    }

    companion object {
        /** Terminal history cap: oldest entries are dropped beyond this. */
        const val MAX_LOG_ENTRIES = 300
    }
}
