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
    var macFilterEnabled by mutableStateOf<Boolean?>(null)
        private set
    var wifiSsidInput by mutableStateOf("")
    var wifiHideSsid by mutableStateOf(false)
    var wifiNewPassword by mutableStateOf("")
    var selectedMode by mutableStateOf<String?>(null)
    var selectedBandWidth by mutableStateOf<String?>(null)
    var selectedTxPower by mutableStateOf<String?>(null)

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
        macFilterEnabled = null
        wifiNewPassword = ""
    }

    // ---- Wi-Fi actions ----

    private suspend fun reloadWifi() {
        val settings = routerClient.getWifiSettings()
        wifiSettings = settings
        wifiSsidInput = settings.ssid
        wifiHideSsid = settings.ssidHidden ?: false
        selectedMode = settings.wlanMode
        selectedBandWidth = settings.bandWidth
        selectedTxPower = settings.txPower
        val blocked = routerClient.getBlockedMacs()
        blockedMacs = blocked.macs
        macFilterEnabled = blocked.filterEnabled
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
            macFilterEnabled = blocked.filterEnabled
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
            val ok = routerClient.applyWifiAdvanced(selectedMode, selectedBandWidth, selectedTxPower)
            if (ok) reloadWifi()
            isLoading = false
        }
    }

    /**
     * Speed presets map onto the router's REAL option lists:
     * 0 = Eco (lowest everything), 1 = Low, 2 = Medium, 3 = Max (highest).
     */
    fun applyWifiPreset(preset: Int) {
        val settings = wifiSettings ?: return
        fun pick(options: List<Pair<String, String>>): String? {
            if (options.isEmpty()) return null
            val idx = when (preset) {
                0 -> 0
                1 -> (options.size - 1) / 3
                2 -> 2 * (options.size - 1) / 3
                else -> options.size - 1
            }
            return options[idx].first
        }
        selectedMode = pick(settings.modeOptions) ?: selectedMode
        selectedBandWidth = pick(settings.bandWidthOptions) ?: selectedBandWidth
        selectedTxPower = pick(settings.txPowerOptions) ?: selectedTxPower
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
                macFilterEnabled = blocked.filterEnabled
            }
            isLoading = false
        }
    }

    fun kickSelectedDevice() {
        val dev = selectedDevice ?: return
        selectedDevice = null
        viewModelScope.launch {
            isLoading = true
            loaderMessage = "Kicking device for 8 seconds..."
            routerClient.kickDevice(dev.macAddress, dev.hostName)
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
            routerClient.blockMacAddress(dev.macAddress, dev.hostName)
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
