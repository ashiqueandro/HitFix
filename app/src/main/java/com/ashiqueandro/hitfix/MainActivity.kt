package com.ashiqueandro.hitfix

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.widget.Button
import android.widget.CompoundButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private enum class NetMode {
        NONE,
        FQ_CODEL,
        TXQUEUELEN,
        BOTH
    }

    private data class AppEntry(
        val label: String,
        val packageName: String,
        val uid: Int
    )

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
    private lateinit var bothNetSwitch: SwitchCompat
    private lateinit var allowlistSwitch: SwitchCompat
    private lateinit var selectAppsBtn: Button
    private lateinit var disableThermalSwitch: SwitchCompat
    private lateinit var ethernetOptSwitch: SwitchCompat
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

    @Suppress("DEPRECATION")
    private fun resolveUid(pm: PackageManager, pkg: String): Int? {
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                pm.getApplicationInfo(pkg, 0)
            }
            appInfo.uid
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun getInstalledAppsCompat(pm: PackageManager): List<ApplicationInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(
                PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
            )
        } else {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }
    }

    private fun getSavedAllowedPackages(): MutableSet<String> {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        return prefs.getStringSet("allowed_pkgs", emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    private fun saveAllowedPackages(pkgs: Set<String>) {
        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("allowed_pkgs", pkgs.toSet()).apply()
    }

    private fun loadInstalledApps(): List<AppEntry> {
        val pm = packageManager
        val apps = getInstalledAppsCompat(pm)
        return apps
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || it.packageName == packageName }
            .mapNotNull { app ->
                val uid = resolveUid(pm, app.packageName) ?: return@mapNotNull null
                val label = app.loadLabel(pm)?.toString().orEmpty().ifBlank { app.packageName }
                AppEntry(label = label, packageName = app.packageName, uid = uid)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    private fun showAppPickerDialog() {
        ioExecutor.execute {
            val apps = loadInstalledApps()
            val selectedPkgs = getSavedAllowedPackages()
            val labels = apps.map { "${it.label}\n(${it.packageName})" }.toTypedArray()
            val checked = apps.map { it.packageName in selectedPkgs }.toBooleanArray()

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("Select apps allowed on internet")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setNegativeButton("Cancel", null)
                    .setNeutralButton("Clear all") { _, _ ->
                        saveAllowedPackages(emptySet())
                        Toast.makeText(this, "Cleared allowed apps", Toast.LENGTH_SHORT).show()
                        if (allowlistSwitch.isChecked) {
                            toggleAllowlist(true)
                        }
                    }
                    .setPositiveButton("Save") { _, _ ->
                        val updated = apps.indices
                            .filter { checked[it] }
                            .map { apps[it].packageName }
                            .toSet()
                        saveAllowedPackages(updated)
                        Toast.makeText(
                            this,
                            "Allowed apps: ${updated.size}",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (allowlistSwitch.isChecked) {
                            toggleAllowlist(true)
                        }
                    }
                    .show()
            }
        }
    }

    private fun isAllowlistActive(): Boolean {
        val (ok, out) = runSu("iptables -L HITFIX_ALLOW -n 2>/dev/null | head -n 1")
        return ok && out.contains("Chain HITFIX_ALLOW")
    }

    private fun applyAllowlistState(enable: Boolean) {
        val selfUid = Process.myUid()
        val pm = packageManager
        val selectedPkgs = getSavedAllowedPackages()
        val allowedUids = selectedPkgs.mapNotNull { pkg -> resolveUid(pm, pkg) }.distinct()

        val ruleLines = buildList {
            add("for bin in iptables ip6tables; do")
            add("  command -v \$bin >/dev/null 2>&1 || continue")
            add("  \$bin -D OUTPUT -j HITFIX_ALLOW 2>/dev/null")
            add("  \$bin -F HITFIX_ALLOW 2>/dev/null")
            add("  \$bin -X HITFIX_ALLOW 2>/dev/null")
            if (enable) {
                add("  \$bin -N HITFIX_ALLOW 2>/dev/null || continue")
                add("  \$bin -A HITFIX_ALLOW -o lo -j RETURN")
                add("  \$bin -A HITFIX_ALLOW -m state --state ESTABLISHED,RELATED -j RETURN 2>/dev/null || \$bin -A HITFIX_ALLOW -m conntrack --ctstate ESTABLISHED,RELATED -j RETURN 2>/dev/null")
                add("  \$bin -A HITFIX_ALLOW -m owner --uid-owner $selfUid -j RETURN")
                add("  \$bin -A HITFIX_ALLOW -p udp --dport 53 -j RETURN")
                add("  \$bin -A HITFIX_ALLOW -p tcp --dport 53 -j RETURN")
                for (uid in allowedUids) {
                    add("  \$bin -A HITFIX_ALLOW -m owner --uid-owner $uid -j RETURN")
                }
                add("  \$bin -A HITFIX_ALLOW -j DROP")
                add("  \$bin -I OUTPUT 1 -j HITFIX_ALLOW")
            }
            add("done")
        }.joinToString("\n")

        runSu(ruleLines)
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

    private fun getActiveInterfaceTelemetry(): String {
        val active = detectActiveInterface() ?: return "Interface: None (Disconnected)"
        val (_, out) = runSu(
            "mtu=\$(cat /sys/class/net/$active/mtu 2>/dev/null); " +
                    "txq=\$(cat /sys/class/net/$active/tx_queue_len 2>/dev/null); " +
                    "if [ -z \"\$txq\" ]; then " +
                    "txq=\$(ip -o link show dev $active 2>/dev/null | sed -n 's/.*qlen \\([0-9]\\+\\).*/\\1/p' | head -n 1); " +
                    "fi; " +
                    "echo \"\$mtu|\$txq\""
        )
        val rawLine = out.lines().firstOrNull { it.contains("|") }?.trim().orEmpty()
        val parts = rawLine.split("|")
        val mtu = parts.getOrElse(0) { "" }.trim().ifEmpty { "N/A" }
        val txq = parts.getOrElse(1) { "" }.trim().ifEmpty { "N/A" }
        return "$active | MTU: $mtu | txqueuelen: $txq"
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
        prefs.edit().remove("orig_txq_map").apply()

        val activeIface = detectActiveInterface()
        val targets = (allIfaces + listOfNotNull(activeIface)).distinct()

        if (targets.isNotEmpty()) {
            val targetsStr = targets.joinToString(" ")
            runSu(
                "for i in $targetsStr; do " +
                        "if [ -f /sys/class/net/\$i/tx_queue_len ]; then " +
                        "ip link set dev \$i txqueuelen 1000 2>/dev/null; " +
                        "fi; done"
            )
        }
    }

    private fun activeNetMode(): NetMode {
        val active = detectActiveInterface() ?: return NetMode.NONE
        val (ok, out) = runSu(
            "tc qdisc show dev $active 2>/dev/null; echo '---'; " +
                    "cat /sys/class/net/$active/tx_queue_len 2>/dev/null"
        )
        if (!ok) return NetMode.NONE
        val sections = out.split("---")
        val qdiscInfo = sections.getOrElse(0) { "" }
        val currentTxq = sections.getOrElse(1) { "" }.trim().toIntOrNull()

        val hasFqCodel = qdiscInfo.contains("fq_codel")
        val hasTxq100 = currentTxq == 100

        return when {
            hasFqCodel && hasTxq100 -> NetMode.BOTH
            hasFqCodel -> NetMode.FQ_CODEL
            hasTxq100 -> NetMode.TXQUEUELEN
            else -> NetMode.NONE
        }
    }

    private fun isThermalDisabled(): Boolean {
        val (_, out) = runSu("getprop init.svc.thermal-engine 2>/dev/null")
        val svcState = out.lines().firstOrNull()?.trim() ?: ""
        return svcState == "stopped"
    }

    private fun isEthernetOptimized(): Boolean {
        val (_, out) = runSu("sysctl -n net.core.busy_poll 2>/dev/null")
        val poll = out.lines().firstOrNull()?.trim()?.toIntOrNull() ?: 0
        return poll >= 50
    }

    private fun applyFqCodel() {
        val activeIface = detectActiveInterface() ?: return
        val targetMtu = resolveTargetMtu(activeIface)
        saveOriginalMtuIfNeeded(activeIface, targetMtu)
        restoreSavedTxq()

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

    private fun applyBothNet() {
        val activeIface = detectActiveInterface() ?: return
        val targetMtu = resolveTargetMtu(activeIface)
        saveOriginalMtuIfNeeded(activeIface, targetMtu)
        saveOriginalTxqIfNeeded(activeIface, 100)

        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        if (!prefs.contains("orig_tcp_cc")) {
            val (_, curCcOut) = runSu("sysctl -n net.ipv4.tcp_congestion_control 2>/dev/null")
            val curCc = curCcOut.lines().firstOrNull()?.trim().orEmpty()
            if (curCc.isNotEmpty() && curCc != "bbr") {
                prefs.edit().putString("orig_tcp_cc", curCc).apply()
            }
        }

        val allIfacesStr = allIfaces.joinToString(" ")
        runSu(
            "for i in $allIfacesStr; do [ -d /sys/class/net/\$i ] && " +
                    "tc qdisc replace dev \$i root fq_codel limit 100 target 500us interval 5ms quantum 300 noecn 2>/dev/null; done; " +
                    "if [ -d /sys/class/net/$activeIface ]; then " +
                    "ip link set dev $activeIface mtu $targetMtu txqueuelen 100; fi; " +
                    "sysctl -w net.ipv4.tcp_congestion_control=bbr 2>/dev/null"
        )
    }

    private fun applyNetOff() {
        val allIfacesStr = allIfaces.joinToString(" ")
        runSu(
            "for i in $allIfacesStr; do [ -d /sys/class/net/\$i ] && tc qdisc del dev \$i root 2>/dev/null; done"
        )
        restoreSavedMtu()
        restoreSavedTxq()

        val prefs = getSharedPreferences("net", Context.MODE_PRIVATE)
        val origCc = prefs.getString("orig_tcp_cc", null)?.takeIf { it.isNotBlank() } ?: "cubic"
        runSu("sysctl -w net.ipv4.tcp_congestion_control=$origCc 2>/dev/null")
        prefs.edit().remove("orig_tcp_cc").apply()
    }

    private fun applyThermalState(disable: Boolean) {
        if (disable) {
            runSu(
                "stop thermal-engine 2>/dev/null; " +
                        "for c in /sys/class/thermal/cooling_device*/cur_state; do " +
                        "[ -w \"\$c\" ] && echo 0 > \"\$c\" 2>/dev/null; done"
            )
        } else {
            runSu("start thermal-engine 2>/dev/null")
        }
    }

    private fun applyEthernetOptimize(enable: Boolean) {
        if (enable) {
            runSu(
                "[ -f /proc/irq/321/smp_affinity ] && echo 10 > /proc/irq/321/smp_affinity 2>/dev/null; " +
                        "[ -f /sys/class/net/eth0/queues/rx-0/rps_cpus ] && echo 10 > /sys/class/net/eth0/queues/rx-0/rps_cpus 2>/dev/null; " +
                        "for state in /sys/devices/system/cpu/cpu4/cpuidle/state*/disable; do " +
                        "[ -f \"\$state\" ] && echo 1 > \"\$state\" 2>/dev/null; " +
                        "done; " +
                        "if [ -f /sys/devices/system/cpu/cpu4/cpufreq/cpuinfo_max_freq ] && [ -f /sys/devices/system/cpu/cpu4/cpufreq/scaling_min_freq ]; then " +
                        "cat /sys/devices/system/cpu/cpu4/cpufreq/cpuinfo_max_freq > /sys/devices/system/cpu/cpu4/cpufreq/scaling_min_freq 2>/dev/null; " +
                        "fi; " +
                        "sysctl -w net.core.busy_poll=50 net.core.busy_read=50 2>/dev/null"
            )
        } else {
            runSu(
                "[ -f /proc/irq/321/smp_affinity ] && echo 03 > /proc/irq/321/smp_affinity 2>/dev/null; " +
                        "[ -f /sys/class/net/eth0/queues/rx-0/rps_cpus ] && echo 00 > /sys/class/net/eth0/queues/rx-0/rps_cpus 2>/dev/null; " +
                        "for state in /sys/devices/system/cpu/cpu4/cpuidle/state*/disable; do " +
                        "[ -f \"\$state\" ] && echo 0 > \"\$state\" 2>/dev/null; " +
                        "done; " +
                        "if [ -f /sys/devices/system/cpu/cpu4/cpufreq/cpuinfo_min_freq ] && [ -f /sys/devices/system/cpu/cpu4/cpufreq/scaling_min_freq ]; then " +
                        "cat /sys/devices/system/cpu/cpu4/cpufreq/cpuinfo_min_freq > /sys/devices/system/cpu/cpu4/cpufreq/scaling_min_freq 2>/dev/null; " +
                        "fi; " +
                        "sysctl -w net.core.busy_poll=0 net.core.busy_read=0 2>/dev/null"
            )
        }
    }

    private fun copyUpiToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Donate UPI ID", donateUpiId))
        Toast.makeText(this, "UPI ID copied", Toast.LENGTH_SHORT).show()
    }

    private fun setControlsEnabled(enabled: Boolean) {
        fqCodelSwitch.isEnabled = enabled
        txqueuelenSwitch.isEnabled = enabled
        bothNetSwitch.isEnabled = enabled
        allowlistSwitch.isEnabled = enabled
        selectAppsBtn.isEnabled = enabled
        disableThermalSwitch.isEnabled = enabled
        ethernetOptSwitch.isEnabled = enabled
    }

    private fun clearSwitchListeners() {
        fqCodelSwitch.setOnCheckedChangeListener(null)
        txqueuelenSwitch.setOnCheckedChangeListener(null)
        bothNetSwitch.setOnCheckedChangeListener(null)
        allowlistSwitch.setOnCheckedChangeListener(null)
        disableThermalSwitch.setOnCheckedChangeListener(null)
        ethernetOptSwitch.setOnCheckedChangeListener(null)
    }

    private fun attachSwitchListeners() {
        fqCodelSwitch.setOnCheckedChangeListener(fqCodelListener)
        txqueuelenSwitch.setOnCheckedChangeListener(txqueuelenListener)
        bothNetSwitch.setOnCheckedChangeListener(bothNetListener)
        allowlistSwitch.setOnCheckedChangeListener(allowlistListener)
        disableThermalSwitch.setOnCheckedChangeListener(thermalListener)
        ethernetOptSwitch.setOnCheckedChangeListener(ethernetOptListener)
    }

    private fun syncUiWithState(
        netMode: NetMode,
        allowlistActive: Boolean,
        thermalOff: Boolean,
        ethernetOptActive: Boolean,
        telemetry: String,
        overrideStatus: String? = null
    ) {
        clearSwitchListeners()

        fqCodelSwitch.isChecked = netMode == NetMode.FQ_CODEL
        txqueuelenSwitch.isChecked = netMode == NetMode.TXQUEUELEN
        bothNetSwitch.isChecked = netMode == NetMode.BOTH
        allowlistSwitch.isChecked = allowlistActive
        disableThermalSwitch.isChecked = thermalOff
        ethernetOptSwitch.isChecked = ethernetOptActive

        setControlsEnabled(true)
        val allowCount = getSavedAllowedPackages().size
        val baseLine = overrideStatus ?: when {
            allowlistActive -> "Allowlist ON ($allowCount apps)."
            netMode != NetMode.NONE -> enabledNote
            thermalOff -> "Thermal engine stopped."
            else -> disabledNote
        }
        status.text = "$baseLine\n$telemetry"

        attachSwitchListeners()
    }

    private fun showNoRootDialog() {
        if (isFinishing || isDestroyed) return
        clearSwitchListeners()
        fqCodelSwitch.isChecked = false
        txqueuelenSwitch.isChecked = false
        bothNetSwitch.isChecked = false
        allowlistSwitch.isChecked = false
        disableThermalSwitch.isChecked = false
        ethernetOptSwitch.isChecked = false
        setControlsEnabled(false)
        status.text = "No root access"

        AlertDialog.Builder(this)
            .setTitle("Root permission required")
            .setMessage("No root access was granted or detected. Hit Fix cannot run without root.")
            .setCancelable(false)
            .setPositiveButton("OK") { dialog, _ -> dialog.dismiss() }
            .show()
    }

    private fun refreshState(overrideStatus: String? = null) {
        ioExecutor.execute {
            val netMode = activeNetMode()
            val allowlistActive = isAllowlistActive()
            val thermalOff = isThermalDisabled()
            val ethernetOptActive = isEthernetOptimized()
            val telemetry = getActiveInterfaceTelemetry()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                syncUiWithState(
                    netMode,
                    allowlistActive,
                    thermalOff,
                    ethernetOptActive,
                    telemetry,
                    overrideStatus
                )
            }
        }
    }

    private fun handleNetSwitchToggle(selectedMode: NetMode, isChecked: Boolean) {
        setControlsEnabled(false)
        if (isChecked) {
            clearSwitchListeners()
            fqCodelSwitch.isChecked = selectedMode == NetMode.FQ_CODEL
            txqueuelenSwitch.isChecked = selectedMode == NetMode.TXQUEUELEN
            bothNetSwitch.isChecked = selectedMode == NetMode.BOTH
            attachSwitchListeners()
        }

        ioExecutor.execute {
            if (!isChecked) {
                applyNetOff()
            } else {
                when (selectedMode) {
                    NetMode.FQ_CODEL -> applyFqCodel()
                    NetMode.TXQUEUELEN -> applyTxqueuelen()
                    NetMode.BOTH -> applyBothNet()
                    NetMode.NONE -> applyNetOff()
                }
            }
            val netMode = activeNetMode()
            val allowlistActive = isAllowlistActive()
            val thermalOff = isThermalDisabled()
            val ethernetOptActive = isEthernetOptimized()
            val telemetry = getActiveInterfaceTelemetry()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                syncUiWithState(
                    netMode,
                    allowlistActive,
                    thermalOff,
                    ethernetOptActive,
                    telemetry
                )
            }
        }
    }

    private fun toggleAllowlist(enable: Boolean) {
        setControlsEnabled(false)
        ioExecutor.execute {
            applyAllowlistState(enable)
            val netMode = activeNetMode()
            val allowlistActive = isAllowlistActive()
            val thermalOff = isThermalDisabled()
            val ethernetOptActive = isEthernetOptimized()
            val telemetry = getActiveInterfaceTelemetry()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                syncUiWithState(
                    netMode,
                    allowlistActive,
                    thermalOff,
                    ethernetOptActive,
                    telemetry
                )
            }
        }
    }

    private fun setThermalStateAsync(disable: Boolean) {
        setControlsEnabled(false)
        ioExecutor.execute {
            applyThermalState(disable)
            val netMode = activeNetMode()
            val allowlistActive = isAllowlistActive()
            val thermalOff = isThermalDisabled()
            val ethernetOptActive = isEthernetOptimized()
            val telemetry = getActiveInterfaceTelemetry()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                syncUiWithState(
                    netMode,
                    allowlistActive,
                    thermalOff,
                    ethernetOptActive,
                    telemetry
                )
            }
        }
    }

    private fun setEthernetOptimizeAsync(enable: Boolean) {
        setControlsEnabled(false)
        ioExecutor.execute {
            applyEthernetOptimize(enable)
            val netMode = activeNetMode()
            val allowlistActive = isAllowlistActive()
            val thermalOff = isThermalDisabled()
            val ethernetOptActive = isEthernetOptimized()
            val telemetry = getActiveInterfaceTelemetry()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                syncUiWithState(
                    netMode,
                    allowlistActive,
                    thermalOff,
                    ethernetOptActive,
                    telemetry
                )
            }
        }
    }

    private val fqCodelListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            handleNetSwitchToggle(NetMode.FQ_CODEL, isChecked)
        }

    private val txqueuelenListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            handleNetSwitchToggle(NetMode.TXQUEUELEN, isChecked)
        }

    private val bothNetListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            handleNetSwitchToggle(NetMode.BOTH, isChecked)
        }

    private val allowlistListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            toggleAllowlist(isChecked)
        }

    private val thermalListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            if (!isChecked) {
                setThermalStateAsync(false)
                return@OnCheckedChangeListener
            }

            clearSwitchListeners()
            disableThermalSwitch.isChecked = false
            attachSwitchListeners()

            AlertDialog.Builder(this)
                .setTitle("Thermal warning")
                .setMessage("Use a mobile cooler or USB fan after enabling this option. Disabling thermal can overheat and harm the processor.")
                .setCancelable(false)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("OK") { _, _ ->
                    setThermalStateAsync(true)
                }
                .show()
        }

    private val ethernetOptListener: CompoundButton.OnCheckedChangeListener =
        CompoundButton.OnCheckedChangeListener { _, isChecked ->
            if (!isChecked) {
                setEthernetOptimizeAsync(false)
                return@OnCheckedChangeListener
            }

            clearSwitchListeners()
            ethernetOptSwitch.isChecked = false
            attachSwitchListeners()

            AlertDialog.Builder(this)
                .setTitle("Ethernet notice")
                .setMessage("This option is only for Ethernet users.")
                .setCancelable(false)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("OK") { _, _ ->
                    setEthernetOptimizeAsync(true)
                }
                .show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        fqCodelSwitch = findViewById(R.id.fqCodelSwitch)
        txqueuelenSwitch = findViewById(R.id.txqueuelenSwitch)
        bothNetSwitch = findViewById(R.id.bothNetSwitch)
        allowlistSwitch = findViewById(R.id.allowlistSwitch)
        selectAppsBtn = findViewById(R.id.selectAppsBtn)
        disableThermalSwitch = findViewById(R.id.disableThermalSwitch)
        ethernetOptSwitch = findViewById(R.id.ethernetOptSwitch)
        status = findViewById(R.id.statusText)
        upiCopyText = findViewById(R.id.upiCopyText)

        upiCopyText.setOnClickListener { copyUpiToClipboard() }
        selectAppsBtn.setOnClickListener { showAppPickerDialog() }

        setControlsEnabled(false)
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
