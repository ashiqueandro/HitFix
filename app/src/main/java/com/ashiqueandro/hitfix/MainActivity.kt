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

    private val mobileIfaces = listOf(
        "rmnet_data0", "rmnet_data1", "rmnet_data2",
        "rmnet_data3", "rmnet_data4", "rmnet_data5", "rmnet_data6"
    )
    private val allIfaces = listOf("wlan0", "eth0") + mobileIfaces

    private val donateUpiId = "ashiquealiiqoneo-1@oksbi"
    private val enabledNote =
        "Note: Download speeds might be lowered. Disable it after gaming, or uninstall & reboot to reinstate phone."
    private val disabledNote = "Disabled — Not Optimised."

    private lateinit var sw: SwitchCompat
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

    private fun isOn(): Boolean {
        val active = detectActiveInterface() ?: return false
        val (ok, out) = runSu(
            "tc qdisc show dev $active 2>/dev/null; echo '---'; cat /sys/class/net/$active/mtu 2>/dev/null"
        )
        if (!ok) return false
        val sections = out.split("---")
        val qdiscInfo = sections.getOrElse(0) { "" }
        val currentMtu = sections.getOrElse(1) { "" }.trim().toIntOrNull() ?: return false
        return qdiscInfo.contains("fq_codel") && currentMtu <= 1480
    }

    private fun applyOn() {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        val activeIface = detectActiveInterface() ?: return
        val targetMtu = resolveTargetMtu(activeIface)

        val (_, origOut) = runSu(
            "if [ -d /sys/class/net/$activeIface ]; then " +
                    "echo \"$activeIface \$(cat /sys/class/net/$activeIface/mtu)\"; fi"
        )
        val origLine = origOut.lines()
            .map { it.trim() }
            .firstOrNull { Regex("^\\S+ \\d+$").matches(it) }

        if (origLine != null) {
            val parts = origLine.split(" ")
            val origMtu = parts[1].toIntOrNull()
            val savedMap = prefs.getString("orig_mtu_map", "")
                ?.lines()
                ?.mapNotNull { line ->
                    val p = line.trim().split(" ")
                    if (p.size == 2) p[0] to line.trim() else null
                }
                ?.toMap()
                ?.toMutableMap()
                ?: mutableMapOf()

            if (!savedMap.containsKey(activeIface) && origMtu != null && origMtu > targetMtu) {
                savedMap[activeIface] = origLine
                prefs.edit().putString("orig_mtu_map", savedMap.values.joinToString("\n")).apply()
            }
        }

        val allIfacesStr = allIfaces.joinToString(" ")
        runSu(
            "for i in $allIfacesStr; do [ -d /sys/class/net/\$i ] && " +
                    "tc qdisc replace dev \$i root fq_codel limit 100 target 500us interval 5ms quantum 300 noecn 2>/dev/null; done; " +
                    "if [ -d /sys/class/net/$activeIface ]; then " +
                    "ip link set dev $activeIface mtu $targetMtu; fi"
        )
    }

    private fun applyOff() {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        val allIfacesStr = allIfaces.joinToString(" ")
        runSu(
            "for i in $allIfacesStr; do [ -d /sys/class/net/\$i ] && tc qdisc del dev \$i root 2>/dev/null; done"
        )

        val restoredIfaces = mutableSetOf<String>()
        val savedMapStr = prefs.getString("orig_mtu_map", null)
        if (!savedMapStr.isNullOrBlank()) {
            savedMapStr.lines().forEach { line ->
                val parts = line.trim().split(" ")
                if (parts.size == 2) {
                    val iface = parts[0]
                    val mtu = parts[1]
                    runSu("if [ -d /sys/class/net/$iface ]; then ip link set dev $iface mtu $mtu; fi")
                    restoredIfaces.add(iface)
                }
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

    private fun copyUpiToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Donate UPI ID", donateUpiId))
        Toast.makeText(this, "UPI ID copied", Toast.LENGTH_SHORT).show()
    }

    private fun showNoRootDialog() {
        if (isFinishing || isDestroyed) return
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = false
        sw.isEnabled = false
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
            val on = isOn()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                sw.setOnCheckedChangeListener(null)
                sw.isChecked = on
                sw.isEnabled = true
                sw.setOnCheckedChangeListener(toggleListener)
                status.text = if (on) enabledNote else disabledNote
            }
        }
    }

    private val toggleListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            sw.isEnabled = false
            ioExecutor.execute {
                if (isChecked) applyOn() else applyOff()
                val on = isOn()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    sw.setOnCheckedChangeListener(null)
                    sw.isChecked = on
                    sw.isEnabled = true
                    sw.setOnCheckedChangeListener(toggleListener)
                    status.text = if (on) enabledNote else disabledNote
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        sw = findViewById(R.id.netSwitch)
        status = findViewById(R.id.statusText)
        upiCopyText = findViewById(R.id.upiCopyText)

        upiCopyText.setOnClickListener { copyUpiToClipboard() }

        sw.isEnabled = false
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