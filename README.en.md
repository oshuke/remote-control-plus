<div align="center">
  <img src="apps/remote-control/assets/icon.svg" width="84" alt="Remote Control" />
  <h1>Remote Control Plus</h1>
  <p><a href="README.md">简体中文</a> · <strong>English</strong></p>
  <p>
    <img src="https://img.shields.io/badge/Platform-Windows%2010%2F11%20%7C%20Android%2010%2B%20%7C%20iOS%2016%2B%20(Beta)-475569?style=flat-square" alt="Platform" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0-64748b?style=flat-square" alt="License" /></a>
  </p>
  <p><strong>Single-exe, P2P-first Windows remote desktop, terminal &amp; AI Agent control tool</strong></p>
  <p>Rust &amp; iroh · No accounts · 144 fps / 4:4:4 · Virtual &amp; Privacy Display · Self-hosted relay only</p>
  <p>
    <a href="https://github.com/oshuke/remote-control-plus/releases"><strong>Plus releases</strong></a> ·
    <a href="https://github.com/Peteroooooooo/remote-control/releases/latest"><strong>Upstream releases</strong></a> ·
    <a href="https://cnb.cool/peteroooooooo/remote-control/-/releases"><strong>Upstream CNB mirror</strong></a>
  </p>
  <p>
    <a href="https://peteroooooooo.github.io/remote-control/?lang=en"><strong>Upstream interactive demo</strong></a>
  </p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/lobby-devices-en-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="docs/images/lobby-devices-en-light.png" />
    <img src="docs/images/lobby-devices-en.png" width="800" alt="Remote Control Lobby" />
  </picture>
</div>

## Upstream and Credits

**Remote Control Plus is a personal-use fork.** I’ve tuned it for my own Android tablet, external keyboard and mouse, and Windows PCs. Keyboard handling, virtual displays, and lock-screen behavior can vary by device. Choose the version that fits your setup. For everyday remote control, I recommend starting with the original. [Upstream repository](https://github.com/Peteroooooooo/remote-control) · [Upstream downloads](https://github.com/Peteroooooooo/remote-control/releases/latest)

Thanks to Peteroooooooo and all upstream contributors for the remote desktop, P2P transport, self-hosted relay, virtual displays, and cross-device control that Plus builds on. This project retains the upstream Git history and AGPL-3.0 license. [License](LICENSE)

Thanks to Leonhart999 for the iOS and iPadOS client and the SLAM & AutoNav console plugin included here from upstream. The iOS client is in testing and requires signing before installation. [iOS build guide](apps/rc-ios/README.md) · [Console plugin](robot_console_plugin/README.md)

## What Plus Adds and Changes

The current base is Remote Control `v1.0.5`. The table covers the cumulative Plus changes. The first-release notes also list the upstream additions and what to test on each device. [Upstream v1.0.5](https://github.com/Peteroooooooo/remote-control/releases/tag/v1.0.5) · [Full first-release notes (Chinese)](CHANGELOG.md#105--plus-首发)

| Area | Changes |
| --- | --- |
| Android home | Larger device cards with a centered connect button, device menu, full-screen previews, and running-app icons. Previews can keep updating during temporary leave and reflect the active desktop or the lock screen. The last available preview is used when there is no active session. |
| Temporary leave | Leave from the Android exit dialog or the Windows viewer toolbar and keep the session open for up to three minutes. Select the same device to resume. Lock on disconnect can be set per PC. |
| Physical mouse | Uses Android's native pointer speed and acceleration in fullscreen with Windows cursor artwork. Buttons, wheel, and drag input map to the current video viewport. The idle cursor returns to an arrow. |
| Keyboard and touch | Detects external keyboards, mice, and trackpads. Hides the floating keyboard button with a physical keyboard and the touch control wheel with a mouse. In Direct Touch, tap for left-click, hold for right-click, and double-tap and drag for left-button drag. Win-key forwarding has an optional Android accessibility key filter and depends on the device. |
| Orientation and virtual display scaling | Home follows device orientation, while the PC Hub and fullscreen prefer landscape. The fullscreen menu sets Windows DPI to 100%–200% on an independent virtual display while keeping the full picture visible. Physical and virtual displays use separate desktop sources, so their scaling stays independent. |
| Windows displays and privacy | Without privacy mode, Plus captures the physical display directly. Privacy mode turns off physical outputs and captures an independent virtual display. Turning privacy off or disconnecting restores physical output; disconnect also locks Windows. Privacy controls require **My Devices** permission and a compatible virtual display driver. |
| Fingerprint-assisted unlock (experimental) | Set or remove a Windows password per PC. After fingerprint verification, Android Keystore protects the stored password. When a remote lock screen is detected, fingerprint verification can authorize the connected session to enter it. This depends on the host's lock-screen input permissions and service mode. |
| Separate app identity and updates | Windows is distributed as the portable `remote-control-plus.exe` with its own data directory, service and firewall rule. Android uses `com.rc.android.plus` and separate signing. Device and relay settings are stored separately, and Plus checks its own GitHub releases for updates. |

Build the Windows executable with `cargo build --release --locked -p remote-control --bin remote-control-plus`. Building Android requires generating the JNI library with Rust and the Android NDK before packaging with Gradle. [Windows and Android build commands and tool versions](.github/workflows/release.yml)

> [!IMPORTANT]
> **Updating & Compatibility**: Major releases are **not guaranteed to stay backward-compatible**. When upgrading across major versions, please **update all Windows PCs, Android devices, and self-hosted `rc-relay` servers together** — mixing old and new versions may cause connection failures or mid-session disconnects.

---

## Key Highlights

- **Native AI Agent & CLI**: One-click Skill install lets Claude Code / Codex call `devices`, `shell`, `exec`, and `cp` across your Windows PCs, reusing lobby connections and permissions.
- **High-FPS Desktop & Virtual Displays**: GPU hardware codec, up to 144 fps, HEVC 4:4:4 crisp text (Windows), and lossless 24-bit PCM audio; built-in SudoVDA virtual display driver (one-click install when needed), cross-display window pulling, clipboard file/folder sync, and lock-screen / UAC control.
- **Privacy Screen**: Available to **My Devices** with optional per-PC auto-enable. It turns off physical outputs and uses an independent virtual display. Disconnect restores physical output and locks Windows; a network outage allows time to reconnect.
- **Android PC Hub**: Liquid Glass hub, Dock, display switcher, external mouse and keyboard support, Win-key passthrough, touch and trackpad gestures, and a privacy virtual display sized for the controller. See the [Android guide](docs/guides/android.en.md).
- **Native Glass UI, Portable Single Exe**: Native Windows 11 Acrylic / Mica Light, Dark, and custom ambient themes + QR share card; ~23 MB single `.exe`, zero accounts, no update nags.
- **Weak-Network Resilience & Multi-Relay Failover**: Built on QUIC with floored BBRv3 congestion control plus FEC and fast retransmission for steadier streams over mobile hotspots and cross-border links; self-hosted `rc-relay` adds a UDP fast path and fast multi-relay failover.
- **End-to-End Encrypted + Built-in Doctor**: QUIC TLS with local Ed25519 keys everywhere; built-in **Network Diagnostics** (`remote-control doctor`) inspects IPv6, NAT, firewall, and relays in one click.

---

## Comparison

| | Remote Control | RustDesk | Sunshine + Moonlight / Apollo | UU Remote | ToDesk / Sunlogin |
| --- | --- | --- | --- | --- | --- |
| **AI Agent / CLI** | **Native `devices`/`shell`/`exec`/`cp` + Skill** | None | None | None | None |
| **Video & Audio** | 144 fps · 4:4:4 · 24-bit lossless | Up to 120 fps · 4:4:4 | **120+ fps · 4:4:4 · True HDR** | Up to 4K 144 fps (paid tier) | Free tier caps quality / FPS |
| **Virtual & Multi-Display** | Built-in SudoVDA (on-demand install) + Privacy Screen + window pulling | Supported (IDD) | Supported (Apollo bundles SudoVDA; stock Sunshine needs driver) | Supported (paid tier) | Paid tier only |
| **Mobile UX** | PC Hub + Dock + **Trackpad / Direct-Touch modes** | Standard full-screen | Standard full-screen | Full-screen + game overlay | Standard full-screen |
| **Gamepad Support** | No | No | **Native multi-gamepad** | **Native gamepad / virtual pad** | Paid tier only |
| **Account & License** | No account · Open-source | No account · Open-source | No account · Open-source | Phone login · Closed-source | Account required · Closed-source / free limits |
| **Connection & Relay** | P2P first · **Self-hosted `rc-relay` only (no free relay)** | P2P first · free public or `hbbs`+`hbbr` | LAN / port-forward / VPN | Vendor servers | Vendor servers |
| **Transport & Weak Net** | **QUIC + dynamic FEC / congestion control + UDP relay** | TCP / KCP / WebRTC, no FEC (`hbbr` TCP-only) | Raw UDP + fixed FEC (no congestion control, LAN-focused) | Proprietary | Proprietary |
| **Platforms** | Windows 10/11 + Android 10+ / iOS 16+ (beta, controller only) | **Cross-platform** | **Cross-platform** | **Cross-platform** | **Cross-platform** |

---

## Current Limitations

- **Narrow platform coverage**: Desktop only supports **Windows 10/11 (x86_64)** — no macOS, Linux desktop, Windows ARM64, or web client (Linux is server-only for `rc-relay`). Mobile officially supports **Android 10+ (arm64) as a controller** (cannot be controlled), with no official iOS / iPadOS release (a sideload-only test build is maintained on the `ios` branch).
- **Basic hole-punching only, no free public relay**: Built-in `iroh` NAT traversal is kept intentionally lightweight, and public nodes only exchange addresses without forwarding media. On restrictive networks, try [EasyTier](https://github.com/EasyTier/EasyTier) first; if it still cannot punch through, **self-host `rc-relay`**.
- **Limited gaming & peripheral support**: No gamepad passthrough, no true HDR passthrough (HDR hosts are tone-mapped to SDR), no AV1 encoding, and no USB or printer redirection; HEVC 4:4:4 currently requires hardware support on both Windows ends.
- **One-way audio & single-window view**: Audio streams host → controller only (no mic passthrough); only one controller can drive a host at a time, and each viewer window shows one screen at a time (no tiled multi-monitor windows), with no Wake-on-LAN.

---

## Network Performance & Self-Hosted Relay

| Network Environment | Connection Method |
| --- | --- |
| Same LAN / Wi-Fi | Direct LAN (1–5 ms) |
| Both IPv6 / Either public IP / Home broadband | Direct / NAT hole-punching |
| [EasyTier](https://github.com/EasyTier/EasyTier) / Tailscale / virtual LAN | Direct over virtual adapter |
| Strict symmetric NAT on both sides | **Try EasyTier first; self-host relay if still blocked** |
| Firewall blocks all UDP | **Self-hosted relay required** (auto TCP fallback) |

> [!TIP]
> **Recommended order for complex networks: Built-in P2P → [EasyTier](https://github.com/EasyTier/EasyTier) → Self-hosted Relay**
> To keep Remote Control clean and lightweight, it only bundles **basic NAT hole-punching** via `iroh` rather than a full mesh VPN stack. If direct connection fails on a restrictive network, **try the open-source [EasyTier](https://github.com/EasyTier/EasyTier) first** (once linked, Remote Control connects directly over the virtual adapter); if even EasyTier cannot punch through, deploy a self-hosted `rc-relay`.

- **Public nodes never relay traffic — private relay must be self-hosted**: Default public iroh nodes only exchange addresses for hole-punching (can be disabled in Settings) and never touch video or input. When P2P fails, **there is no free public media relay — you must run `rc-relay` yourself**.
- **Built for weak & cross-border links**: Everything runs over QUIC to avoid TCP head-of-line blocking, using floored BBRv3 (prevents rate collapse on a still desktop) and active probing to distinguish random packet loss from real congestion. Under hotspot or cross-border loss, it raises video Reed-Solomon FEC and audio RED redundancy instead of blindly tanking bitrate, and drops stale frames rather than queueing latency.
- **UDP relay fast path + fast multi-relay failover**: `rc-relay` prefers a **`7843/UDP` fast path** to avoid TCP-over-TCP head-of-line blocking, seamlessly falling back to `7843/TCP` when UDP is blocked (`7842/UDP` assists hole-punching), with concurrent IPv4/IPv6 dialing. Clients connect to all configured relays simultaneously, probe paths every 500 ms, fall back from a dropped direct path in ~2 s, pick by RTT/loss, and fail over an optional **Primary relay** in ~2.5 s (switching back after 30 s stable).
- **Network Diagnostics**: Run **Settings → Network Diagnostics** or `remote-control doctor` to check IPv6, firewall, TUN adapters, and relay reachability.

---

## Quick Start

### 1. Remote Desktop & Virtual Displays

Download `remote-control-plus.exe` (portable, no installation). It uses a separate app identity, device data directory, background service, and firewall rule, so it can run alongside the original app:

- **LAN**: Click **Control** under **Temporary Devices** and wait for approval.
- **Across Networks**: Click **Copy Connection Code** (or the split QR button to show a QR code / copy a share card), then press `Ctrl+V` on the controller. Codes are single-use and valid for 1 hour.
- **Frequent Devices**: Click **Remember** to pair as **Trusted Devices**; promote to **My Devices** (`···` menu) for prompt-free double-click access.
- **Virtual Displays & Window Pulling**: Install the driver and create virtual screens on headless PCs in **Settings → Virtual Displays** or the viewer toolbar's display menu, and pull windows from other displays with one click.
- **Privacy Screen**: Available to **My Devices** and requires the SudoVDA virtual display driver. Toggle it from the Windows toolbar or Android session menu, or enable it automatically per PC.

### 2. Control a PC from Your Phone / Tablet

Install `remote-control-plus.apk` (Android 10+, arm64). It can coexist with the original app thanks to its separate package name and signing key. LAN PCs appear automatically. Across networks, tap **+** to paste a connection code, scan a QR code offline, or pick an image from your gallery.

- Connects into the **PC Hub** (live preview + display switcher + running window cards + bottom Dock): tap once to focus, tap again for full screen. Full screen includes **Trackpad, Direct-Touch and Peripheral modes** with two-finger scroll and stylus support; attaching a magnetic keyboard, Bluetooth keyboard/mouse or USB mouse switches to Peripheral mode automatically — see the [Android Guide](docs/guides/android.en.md) for all gestures.

<p align="center">
  <img src="docs/images/android-hub-en.png" width="760" alt="Android PC Hub" />
</p>

### 3. Background Service

Enable in **Settings → Background Service → Install** (admin): adds boot auto-start, background presence, and lock-screen / sign-in / UAC control (lock-screen applies to **My Devices** only). Plus config prefers `%APPDATA%\remote-control-plus` and falls back to `%LOCALAPPDATA%`, the user profile, or the exe folder when that location is not writable; `RC_DATA_DIR` overrides it.

### 4. AI Agent & CLI

Install via **Settings → AI Integration → AI Skills → Install** on the controller PC so Claude Code / Codex can run commands and copy files across PCs (**My Devices** run without prompts; elevated when the background service is installed).

The exe is not added to PATH; pass its full path on the CLI (in PowerShell: `& "D:\path\remote-control-plus.exe" devices`):

```powershell
remote-control devices                          # List online devices
remote-control shell laptop                     # Interactive remote PowerShell
remote-control exec laptop "git status"         # Run a remote command (supports --cwd)
remote-control cp .\report.pdf laptop:Desktop   # Upload file/folder (reverse args to download)
```

<details>
<summary>All CLI commands</summary>

| Command | What it does |
|---|---|
| `remote-control` | Open the lobby window |
| `devices` | List devices and online status |
| `shell <device>` | Interactive remote PowerShell |
| `exec <device> "<command>"` | Run one command remotely |
| `cp <from> <to>` | Copy files/folders (`device:path` for remote side) |
| `set <setting> <value> …` | Change settings, see [section 6](#6-command-line-setup--batch-deployment) |
| `install-service` / `uninstall-service` | Install / remove background service (admin) |
| `service-status` | Show background service status |
| `doctor` | Diagnose IPv6, firewall, TUN, and relays |
| `update` | Check for and install updates |
| `id` / `host` | Print device ID / stay online headless |

</details>

### 5. Deploy a Private Relay (Required When P2P Fails)

```yaml
services:
  rc-relay:
    image: ghcr.io/peteroooooooo/rc-relay:latest
    container_name: rc-relay
    restart: unless-stopped
    network_mode: host
    volumes:
      - rc-relay:/var/lib/rc-relay

volumes:
  rc-relay:
```

1. Open `7843/TCP`, `7843/UDP` (relay & UDP fast path), and `7842/UDP` (NAT hole-punching) in your firewall / cloud security group.
2. Copy the relay code from `docker logs rc-relay` or `docker exec -it rc-relay ui` into **Settings → Private Relays**.
3. For Raspberry Pi / home broadband setups see [Home Broadband Relay Guide](docs/guides/home-relay.en.md); for custom domains & TLS see [apps/rc-relay/README.en.md](apps/rc-relay/README.en.md).

   ![Relay TUI](docs/images/relay-tui.png)

### 6. Command-Line Setup & Batch Deployment

```powershell
remote-control set relay rcr1… public off host-only on   # Join private relay, disable public assist, host only
remote-control set allow <controller-id-or-rc1-code>     # Authorize controller for auto-accept (repeatable)
remote-control set relay rcr1A… relay rcr1B…             # Multiple relays with auto-selection
remote-control install-service                           # Install background service (admin)
```

<details>
<summary>All <code>set</code> options &amp; batch <code>deploy.bat</code> template</summary>

| Setting | Value | In the window / Notes |
|---|---|---|
| `relay` | relay code `rcr1…` | Private Relays |
| `allow` | 64-char hex device ID or `rc1…` code | Authorize controller as "My PC" (auto-accept); repeatable, hot-reloaded without restarting the service |
| `revoke` | device ID or `rc1…` code | Revoke controller authorization and disconnect active sessions |
| `public` / `lan` | `on` / `off` | Public Relay Assist / LAN Discovery |
| `name` | name (`""` for computer name) | Device Name |
| `language` | `auto` / `zh` / `en` | Language |
| `boot` / `lock` / `awake` | `on` / `off` | Auto-start / Lock-screen / Keep awake (service) |
| `host-only` | `on` / `off` | Host Only (CLI-only, hides controller UI) |

Place `deploy.bat` next to `remote-control-plus.exe` (**Run as administrator** if installing the service):

```bat
@echo off
"%~dp0remote-control-plus.exe" set relay rcr1… public off host-only on
"%~dp0remote-control-plus.exe" install-service
pause
```

To authorize additional ops machines or revoke an old one later (live, no service restart needed):

```powershell
remote-control set allow <second-controller-id-or-rc1-code>
remote-control set revoke <old-controller-id>
```

</details>

---

## Updating & License

- Open **Settings → Check for Updates** or run `remote-control-plus.exe update` to check the Plus GitHub releases. **On major releases, check compatibility across Windows PCs, Android devices, and self-hosted relays.**
- Licensed under AGPL-3.0, see [LICENSE](LICENSE).
