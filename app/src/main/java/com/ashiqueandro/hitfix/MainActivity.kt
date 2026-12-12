package com.ashiqueandro.hitfix

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.CompoundButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private enum class Mode {
        NONE,
        FQ_CODEL,
        TXQUEUELEN
    }

    private val mobileIfaces = listOf(
        "rmnet_data0", "rmnet_data1", "rmnet_data2",
        "rmnet_data3", "rmnet_data4", "rmnet_data5", "rmnet_data6"
    )
    private val allIfaces = listOf("wlan0", "eth0") + mobileIfaces

    private val donateUpiId = "ashiquealiiqoneo-1@oksbi"
    private val enabledNote =
        "Note: Download speeds might be lowered. Disable it after gaming, or uninstall & reboot to reinstate phone."
    private val disabledNote = "Disabled — Not Optimised."

    private lateinit var fqCodelSwitch: SwitchCompat
    private lateinit var txqueuelenSwitch: SwitchCompat
    private lateinit var status: TextView
    private lateinit var upiCopyText: TextView
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private fun runSu(cmd: String): Pair<Boolean, String> {
        return try {
            val process = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            val exitCode = process.waitFor()
            Pair(exitCode == 0, output)
        } catch (e: Exception) {
            Pair(false, "ERROR: ${e.message ?: "su failed"}")
        }
    }

    private fun checkRootAccess(): Boolean {
        val (ok, output) = runSu("id -u")
        return ok && output.lines().lastOrNull()?.trim() == "0"
    }

    private fun detectActiveInterface(): String? {
        val (routeOk, routeOut) = runSu("ip route show default 2>/dev/null")
        if (routeOk && routeOut.isNotBlank()) {
            for (line in routeOut.lines()) {
                val tokens = line.trim().split(Regex("\\s+"))
                val devIdx = tokens.indexOf("dev")
                if (devIdx != -1 && devIdx + 1 < tokens.size) {
                    val iface = tokens[devIdx + 1]
                    if (iface in allIfaces) return iface
                }
            }
        }

        val checkOrder = listOf("eth0", "wlan0") + mobileIfaces
        val (_, stateOut) = runSu(
            "for i in ${checkOrder.joinToString(" ")}; do " +
                    "if [ -d /sys/class/net/\$i ]; then " +
                    "oper=\$(cat /sys/class/net/\$i/operstate 2>/dev/null); " +
                    "carr=\$(cat /sys/class/net/\$i/carrier 2>/dev/null); " +
                    "echo \"\$i \$oper \$carr\"; fi; done"
        )
        val stateMap = mutableMapOf<String, Pair<String, String>>()
        stateOut.lines().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.isNotEmpty()) {
                val oper = parts.getOrElse(1) { "" }
                val carr = parts.getOrElse(2) { "" }
                stateMap[parts[0]] = Pair(oper, carr)
            }
        }

        for (iface in checkOrder) {
            val (oper, carr) = stateMap[iface] ?: continue
            if (oper == "up" || carr == "1") return iface
        }
        return stateMap.keys.firstOrNull()
    }

    private fun resolveTargetMtu(activeIface: String): Int {
        val (_, mtuOut) = runSu("cat /sys/class/net/$activeIface/mtu 2>/dev/null")
        val ifaceMtu = mtuOut.lines().firstOrNull()?.trim()?.toIntOrNull() ?: 1500

        val (_, pmtuOut) = runSu(
            "ip route get 1.1.1.1 2>/dev/null | sed -n 's/.*mtu \\([0-9]\\+\\).*/\\1/p' | head -n 1"
        )
        val pathMtu = pmtuOut.trim().toIntOrNull()

        val observedMtu = when {
            pathMtu != null && pathMtu in 576..9000 -> minOf(ifaceMtu, pathMtu)
            else -> ifaceMtu
        }.coerceIn(1280, 1500)

        return minOf(observedMtu, 1480)
    }

    private fun parseValueMap(raw: String?): MutableMap<String, Int> {
        val map = mutableMapOf<String, Int>()
        raw?.lines()?.forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size == 2) {
                val value = parts[1].toIntOrNull()
                if (value != null) {
                    map[parts[0]] = value
                }
            }
        }
        return map
    }

    private fun saveOriginalMtuIfNeeded(activeIface: String, targetMtu: Int) {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        val (_, origOut) = runSu(
            "if [ -d /sys/class/net/$activeIface ]; then " +
                    "echo \"$activeIface \$(cat /sys/class/net/$activeIface/mtu)\"; fi"
        )
        val origLine = origOut.lines()
            .map { it.trim() }
            .firstOrNull { Regex("^\\S+ \\d+$").matches(it) } ?: return

        val parts = origLine.split(" ")
        val origMtu = parts[1].toIntOrNull() ?: return
        val savedMap = parseValueMap(prefs.getString("orig_mtu_map", ""))

        if (!savedMap.containsKey(activeIface) && origMtu > targetMtu) {
            savedMap[activeIface] = origMtu
            val serialized = savedMap.entries.joinToString("\n") { "${it.key} ${it.value}" }
            prefs.edit().putString("orig_mtu_map", serialized).apply()
        }
    }

    private fun saveOriginalTxqIfNeeded(activeIface: String, targetTxq: Int = 100) {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        val (_, origOut) = runSu(
            "if [ -f /sys/class/net/$activeIface/tx_queue_len ]; then " +
                    "echo \"$activeIface \$(cat /sys/class/net/$activeIface/tx_queue_len)\"; fi"
        )
        val origLine = origOut.lines()
            .map { it.trim() }
            .firstOrNull { Regex("^\\S+ \\d+$").matches(it) } ?: return

        val parts = origLine.split(" ")
        val origTxq = parts[1].toIntOrNull() ?: return
        val savedMap = parseValueMap(prefs.getString("orig_txq_map", ""))

        if (!savedMap.containsKey(activeIface) && origTxq != targetTxq) {
            savedMap[activeIface] = origTxq
            val serialized = savedMap.entries.joinToString("\n") { "${it.key} ${it.value}" }
            prefs.edit().putString("orig_txq_map", serialized).apply()
        }
    }

    private fun restoreSavedMtu() {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        val restoredIfaces = mutableSetOf<String>()
        val savedMap = parseValueMap(prefs.getString("orig_mtu_map", null))

        if (savedMap.isNotEmpty()) {
            savedMap.forEach { (iface, mtu) ->
                runSu("if [ -d /sys/class/net/$iface ]; then ip link set dev $iface mtu $mtu; fi")
                restoredIfaces.add(iface)
            }
            prefs.edit().remove("orig_mtu_map").apply()
        }

        val activeIface = detectActiveInterface()
        val fallbackTargets = (mobileIfaces + listOfNotNull(activeIface))
            .distinct()
            .filterNot { it in restoredIfaces }

        if (fallbackTargets.isNotEmpty()) {
            val targetsStr = fallbackTargets.joinToString(" ")
            runSu(
                "for i in $targetsStr; do " +
                        "if [ -d /sys/class/net/\$i ]; then " +
                        "cur=\$(cat /sys/class/net/\$i/mtu 2>/dev/null); " +
                        "[ -n \"\$cur\" ] && [ \"\$cur\" -lt 1500 ] && ip link set dev \$i mtu 1500; " +
                        "fi; done"
            )
        }
    }

    private fun restoreSavedTxq() {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        val restoredIfaces = mutableSetOf<String>()
        val savedMap = parseValueMap(prefs.getString("orig_txq_map", null))

        if (savedMap.isNotEmpty()) {
            savedMap.forEach { (iface, txq) ->
                runSu(
                    "if [ -d /sys/class/net/$iface ]; then " +
                            "ip link set dev $iface txqueuelen $txq; fi"
                )
                restoredIfaces.add(iface)
            }
            prefs.edit().remove("orig_txq_map").apply()
        }

        val activeIface = detectActiveInterface()
        val fallbackTargets = (allIfaces + listOfNotNull(activeIface))
            .distinct()
            .filterNot { it in restoredIfaces }

        if (fallbackTargets.isNotEmpty()) {
            val targetsStr = fallbackTargets.joinToString(" ")
            runSu(
                "for i in $targetsStr; do " +
                        "if [ -f /sys/class/net/\$i/tx_queue_len ]; then " +
                        "cur=\$(cat /sys/class/net/\$i/tx_queue_len 2>/dev/null); " +
                        "[ -n \"\$cur\" ] && [ \"\$cur\" -eq 100 ] && ip link set dev \$i txqueuelen 1000; " +
                        "fi; done"
            )
        }
    }

    private fun activeMode(): Mode {
        val active = detectActiveInterface() ?: return Mode.NONE
        val (ok, out) = runSu(
            "tc qdisc show dev $active 2>/dev/null; echo '---'; " +
                    "cat /sys/class/net/$active/mtu 2>/dev/null; echo '---'; " +
                    "cat /sys/class/net/$active/tx_queue_len 2>/dev/null"
        )
        if (!ok) return Mode.NONE
        val sections = out.split("---")
        val qdiscInfo = sections.getOrElse(0) { "" }
        val currentMtu = sections.getOrElse(1) { "" }.trim().toIntOrNull() ?: return Mode.NONE
        val currentTxq = sections.getOrElse(2) { "" }.trim().toIntOrNull()

        if (currentMtu > 1480) return Mode.NONE
        if (qdiscInfo.contains("fq_codel")) return Mode.FQ_CODEL
        if (currentTxq == 100) return Mode.TXQUEUELEN
        return Mode.NONE
    }

    private fun applyFqCodel() {
        val activeIface = detectActiveInterface() ?: return
        val targetMtu = resolveTargetMtu(activeIface)
        saveOriginalMtuIfNeeded(activeIface, targetMtu)

        val allIfacesStr = allIfaces.joinToString(" ")
        runSu(
            "for i in $allIfacesStr; do [ -d /sys/class/net/\$i ] && " +
                    "tc qdisc replace dev \$i root fq_codel limit 100 target 500us interval 5ms quantum 300 noecn 2>/dev/null; done; " +
                    "if [ -d /sys/class/net/$activeIface ]; then " +
                    "ip link set dev $activeIface mtu $targetMtu; fi"
        )
    }

    private fun applyTxqueuelen() {
        val activeIface = detectActiveInterface() ?: return
        val targetMtu = resolveTargetMtu(activeIface)
        saveOriginalMtuIfNeeded(activeIface, targetMtu)
        saveOriginalTxqIfNeeded(activeIface, 100)

        val allIfacesStr = allIfaces.joinToString(" ")
        runSu(
            "for i in $allIfacesStr; do [ -d /sys/class/net/\$i ] && " +
                    "tc qdisc del dev \$i root 2>/dev/null; done; " +
                    "if [ -d /sys/class/net/$activeIface ]; then " +
                    "ip link set dev $activeIface mtu $targetMtu txqueuelen 100; fi"
        )
    }

    private fun applyOff() {
        val allIfacesStr = allIfaces.joinToString(" ")
        runSu(
            "for i in $allIfacesStr; do [ -d /sys/class/net/\$i ] && tc qdisc del dev \$i root 2>/dev/null; done"
        )
        restoreSavedMtu()
        restoreSavedTxq()
    }

    private fun copyUpiToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Donate UPI ID", donateUpiId))
        Toast.makeText(this, "UPI ID copied", Toast.LENGTH_SHORT).show()
    }

    private fun setSwitchesEnabled(enabled: Boolean) {
        fqCodelSwitch.isEnabled = enabled
        txqueuelenSwitch.isEnabled = enabled
    }

    private fun syncUiWithMode(mode: Mode) {
        fqCodelSwitch.setOnCheckedChangeListener(null)
        txqueuelenSwitch.setOnCheckedChangeListener(null)

        fqCodelSwitch.isChecked = mode == Mode.FQ_CODEL
        txqueuelenSwitch.isChecked = mode == Mode.TXQUEUELEN

        setSwitchesEnabled(true)
        status.text = if (mode != Mode.NONE) enabledNote else disabledNote

        fqCodelSwitch.setOnCheckedChangeListener(fqCodelListener)
        txqueuelenSwitch.setOnCheckedChangeListener(txqueuelenListener)
    }

    private fun showNoRootDialog() {
        if (isFinishing || isDestroyed) return
        fqCodelSwitch.setOnCheckedChangeListener(null)
        txqueuelenSwitch.setOnCheckedChangeListener(null)
        fqCodelSwitch.isChecked = false
        txqueuelenSwitch.isChecked = false
        setSwitchesEnabled(false)
        status.text = "No root access"

        AlertDialog.Builder(this)
            .setTitle("Root permission required")
            .setMessage("No root access was granted or detected. Hit Fix cannot run without root.")
            .setCancelable(false)
            .setPositiveButton("OK") { dialog, _ -> dialog.dismiss() }
            .show()
    }

    private fun refreshState() {
        ioExecutor.execute {
            val mode = activeMode()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                syncUiWithMode(mode)
            }
        }
    }

    private val fqCodelListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            setSwitchesEnabled(false)
            if (isChecked) {
                txqueuelenSwitch.setOnCheckedChangeListener(null)
                txqueuelenSwitch.isChecked = false
                txqueuelenSwitch.setOnCheckedChangeListener(txqueuelenListener)
            }
            ioExecutor.execute {
                if (isChecked) applyFqCodel() else applyOff()
                val mode = activeMode()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    syncUiWithMode(mode)
                }
            }
        }

    private val txqueuelenListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            setSwitchesEnabled(false)
            if (isChecked) {
                fqCodelSwitch.setOnCheckedChangeListener(null)
                fqCodelSwitch.isChecked = false
                fqCodelSwitch.setOnCheckedChangeListener(fqCodelListener)
            }
            ioExecutor.execute {
                if (isChecked) applyTxqueuelen() else applyOff()
                val mode = activeMode()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    syncUiWithMode(mode)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        fqCodelSwitch = findViewById(R.id.fqCodelSwitch)
        txqueuelenSwitch = findViewById(R.id.txqueuelenSwitch)
        status = findViewById(R.id.statusText)
        upiCopyText = findViewById(R.id.upiCopyText)

        upiCopyText.setOnClickListener { copyUpiToClipboard() }

        setSwitchesEnabled(false)
        status.text = "Checking root access..."

        ioExecutor.execute {
            val hasRoot = checkRootAccess()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!hasRoot) {
                    showNoRootDialog()
                } else {
                    refreshState()
                }
            }
        }
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}