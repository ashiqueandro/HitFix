
A low-latency network optimization tool for **rooted Android** devices.

-Features: fq_codel / txque / combined methods, per-app internet allowlist (QUERY_ALL_PACKAGES), and confirmation dialogs for Disable thermal and Ethernet optimize.
-Scope & Safety: Note that thermal and Ethernet sysfs tweaks are best-effort and hardware-dependent and a reboot restores temporary-root state.
- active-interface telemetry 
- **FQ-codel method:** Applies `fq_codel` queuing discipline and caps interface MTU on active Wi-Fi/mobile interfaces.
- **txque method:** Sets `txqueuelen 100` and caps interface MTU  for lower transmit queue latency.
- **Dynamic MTU Capping**: Adjusts active-connection MTU (capped at `1500`) via `ip link set` to help prevent packet fragmentation on connections with lower effective path MTU.
- Dual-SIM & Interface Restoration**: Handles active interfaces—including secondary/dual-SIM cellular interfaces (`rmnet_data*`)—and restores default MTU values when disabled.
- Root Access Check: Verifies root availability on launch before enabling network controls.

## Requirements
- Android 12+ (API 31+) with root access.
- Rooted Android device (`su` access)
- Android Studio / Gradle (only if building from source)

## Installation
1. Go to the **Releases** section on GitHub and download `app-release.apk` .
2. Install the APK on your rooted Android device and grant root permissions.

## Disclaimer
Modifying network interface parameters (`tc qdisc` and `ip link` MTU settings) & thermal requires root privileges and may behave differently depending on the device kernel, ROM, or carrier/ISP network. Use at your own discretion.

## screenshot
<img width="1436" height="2216" alt="IMG_20261222_122720" src="https://github.com/user-attachments/assets/3b805710-36e2-427c-a7ac-f49b87b437d7" />

