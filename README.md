<img width="1257" height="666" alt="image" src="https://github.com/user-attachments/assets/a3c456a4-0f45-4684-b879-24f056256959" /># HitFix

A low-latency network optimization tool for **rooted Android** devices.

## Features
**Both method toggle, active-interface telemetry added
**FQ-codel method:** Applies `fq_codel` queuing discipline and caps interface MTU on active Wi-Fi/mobile interfaces.
**txque method:** Sets `txqueuelen 100` and caps interface MTU  for lower transmit queue latency.
- **Dynamic MTU Capping**: Adjusts active-connection MTU (capped at `1500`) via `ip link set` to help prevent packet fragmentation on connections with lower effective path MTU.
- **Dual-SIM & Interface Restoration**: Handles active interfaces—including secondary/dual-SIM cellular interfaces (`rmnet_data*`)—and restores default MTU values when disabled.
- **Root Access Check**: Verifies root availability on launch before enabling network controls.

## Requirements
- Rooted Android device (`su` access)
- Android Studio / Gradle (only if building from source)

## Installation
1. Go to the **Releases** section on GitHub and download `app-release.apk` from **v1.0**.
2. Install the APK on your rooted Android device and grant root permissions.

## Disclaimer
Modifying network interface parameters (`tc qdisc` and `ip link` MTU settings) requires root privileges and may behave differently depending on the device kernel, ROM, or carrier/ISP network. Use at your own discretion.
