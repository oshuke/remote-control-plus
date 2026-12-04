//! Privacy screen (Option A): runs the desktop exclusively on a SudoVDA virtual
//! display while disabling all physical display paths via Windows CCD
//! (`SetDisplayConfig`) and blocking local physical mouse/keyboard input.
//!
//! Security & recovery guarantees:
//! - While enabled, `SetDisplayConfig` is called WITHOUT `SDC_SAVE_TO_DATABASE`
//!   so an unexpected power loss or reboot automatically restores the original
//!   physical topology from Windows' CCD database.
//! - A recovery marker (`privacy-restore.json`) is persisted next to `device.key`
//!   before disabling physical displays; on startup after a crash, physical
//!   displays are restored immediately.
//! - Active turn-off by the controller restores physical displays directly (no lock).
//! - Unexpected disconnect / drop waits `RECONNECT_GRACE` (12 s); if the same
//!   controller does not reconnect in time, Windows is locked (`LockWorkStation`)
//!   FIRST — and confirmed on the lock desktop — BEFORE physical displays are
//!   re-enabled, so bystanders never see the unlocked desktop.

use std::{
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use anyhow::{Result, anyhow, bail};
use serde::{Deserialize, Serialize};
use windows::Win32::{
    Devices::Display::{
        DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME, DISPLAYCONFIG_DEVICE_INFO_HEADER,
        DISPLAYCONFIG_MODE_INFO, DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE,
        DISPLAYCONFIG_MODE_INFO_TYPE_TARGET,
        DISPLAYCONFIG_PATH_INFO, DISPLAYCONFIG_SOURCE_DEVICE_NAME, DisplayConfigGetDeviceInfo,
        GetDisplayConfigBufferSizes, QDC_ONLY_ACTIVE_PATHS, QDC_VIRTUAL_MODE_AWARE,
        QueryDisplayConfig, SDC_ALLOW_CHANGES, SDC_APPLY, SDC_TOPOLOGY_EXTEND,
        SDC_TOPOLOGY_INTERNAL, SDC_USE_DATABASE_CURRENT, SDC_USE_SUPPLIED_DISPLAY_CONFIG,
        SDC_VIRTUAL_MODE_AWARE, SetDisplayConfig, DISPLAYCONFIG_SCALING_ASPECTRATIOCENTEREDMAX,
        DISPLAYCONFIG_SCALING_IDENTITY,
    },
    Foundation::{ERROR_SUCCESS, LPARAM, LRESULT, LUID, POINTL, WPARAM},
    Graphics::Gdi::{
        DEVMODEW, DISPLAYCONFIG_PATH_ACTIVE, DISPLAYCONFIG_PATH_CLONE_GROUP_INVALID,
        DISPLAYCONFIG_PATH_DESKTOP_IMAGE_IDX_INVALID, DISPLAYCONFIG_PATH_MODE_IDX_INVALID,
        DISPLAYCONFIG_PATH_SOURCE_MODE_IDX_INVALID, DISPLAYCONFIG_PATH_SUPPORT_VIRTUAL_MODE,
        DISPLAYCONFIG_PATH_TARGET_MODE_IDX_INVALID, ENUM_CURRENT_SETTINGS, EnumDisplaySettingsW,
    },
    System::{
        LibraryLoader::GetModuleHandleW,
        Shutdown::LockWorkStation,
        Threading::GetCurrentThreadId,
    },
    UI::WindowsAndMessaging::{
        CallNextHookEx, DispatchMessageW, GetMessageW, HHOOK, KBDLLHOOKSTRUCT, LLKHF_INJECTED,
        LLMHF_INJECTED, MSG, MSLLHOOKSTRUCT, PostThreadMessageW, SetWindowsHookExW,
        TranslateMessage, UnhookWindowsHookEx, WH_KEYBOARD_LL, WH_MOUSE_LL, WM_QUIT,
    },
};
use windows::core::HSTRING;

use crate::{
    proto::VdisplaySpec,
    desktop_icons,
    i18n::tr,
    log,
    vdisplay::{
        self, DisplayKind, DisplaySource, DriverState, VirtualDisplayInfo, VirtualDisplayManager,
    },
};

/// Grace period after an unexpected disconnect before locking & restoring physical displays.
pub const RECONNECT_GRACE: Duration = Duration::from_secs(12);
/// Shorter grace period when QUIC already waited `IDLE_TIMEOUT` (10 s) to detect silence.
pub const TIMEOUT_RECONNECT_GRACE: Duration = Duration::from_secs(4);

/// Recovery file stored next to `device.key`.
pub fn recovery_path(key_path: &Path) -> PathBuf {
    key_path.with_file_name("privacy-restore.json")
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
struct RecoveryMarker {
    version: u32,
    had_physical: bool,
    created_vdisp_id: Option<String>,
    /// Raw little-endian bytes of `DISPLAYCONFIG_PATH_INFO` slice captured before privacy mode.
    paths_hex: String,
    /// Raw little-endian bytes of `DISPLAYCONFIG_MODE_INFO` slice captured before privacy mode.
    modes_hex: String,
    /// Desktop icon layout captured before privacy mode so crash recovery also restores icons.
    #[serde(default)]
    icon_snap: Option<desktop_icons::Snapshot>,
}

fn encode_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

fn privacy_virtual_spec(
    session_spec: Option<VdisplaySpec>,
    primary_spec: (u32, u32, u32, u16),
) -> (u16, u16, u16, u16, DisplayKind) {
    match session_spec.filter(|spec| {
        spec.width >= 640 && spec.height >= 480 && spec.hz >= 30
    }) {
        Some(spec) => (spec.width, spec.height, spec.hz, 100, DisplayKind::Session),
        None => {
            let (w, h, hz) = choose_virtual_spec(primary_spec.0, primary_spec.1, primary_spec.2);
            (w, h, hz, primary_spec.3, DisplayKind::Temporary)
        }
    }
}

fn decode_hex(s: &str) -> Option<Vec<u8>> {
    let b = s.as_bytes();
    if !b.len().is_multiple_of(2) {
        return None;
    }
    let val = |c: u8| -> Option<u8> {
        match c {
            b'0'..=b'9' => Some(c - b'0'),
            b'a'..=b'f' => Some(c - b'a' + 10),
            b'A'..=b'F' => Some(c - b'A' + 10),
            _ => None,
        }
    };
    let mut out = Vec::with_capacity(b.len() / 2);
    for chunk in b.chunks_exact(2) {
        out.push((val(chunk[0])? << 4) | val(chunk[1])?);
    }
    Some(out)
}

fn structs_to_hex<T: Copy>(items: &[T]) -> String {
    let bytes = unsafe {
        std::slice::from_raw_parts(items.as_ptr() as *const u8, std::mem::size_of_val(items))
    };
    encode_hex(bytes)
}

fn structs_from_hex<T: Copy + Default>(hex: &str) -> Option<Vec<T>> {
    let bytes = decode_hex(hex)?;
    let elem = size_of::<T>();
    if elem == 0 || !bytes.len().is_multiple_of(elem) {
        return None;
    }
    let count = bytes.len() / elem;
    let mut out = vec![T::default(); count];
    if count > 0 {
        unsafe {
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), out.as_mut_ptr() as *mut u8, bytes.len());
        }
    }
    Some(out)
}

fn same_luid(a: LUID, b: LUID) -> bool {
    a.LowPart == b.LowPart && a.HighPart == b.HighPart
}

/// Clamps a physical primary display's `(width, height, hz)` into SudoVDA's
/// accepted bounds (even dimensions, long side 1280..=3840, short side 720..=2160,
/// hz 60..=240).
pub(crate) fn choose_virtual_spec(w: u32, h: u32, hz: u32) -> (u16, u16, u16) {
    if w == 0 || h == 0 {
        return (vdisplay::DEFAULT_WIDTH, vdisplay::DEFAULT_HEIGHT, vdisplay::DEFAULT_HZ);
    }
    let portrait = h > w;
    let long = w.max(h).clamp(1280, 3840) & !1;
    let short = h.min(w).clamp(720, 2160) & !1;
    let (cw, ch) = if portrait { (short as u16, long as u16) } else { (long as u16, short as u16) };
    let chz = (hz.clamp(60, 240)) as u16;
    vdisplay::validate_spec(cw, ch, chz).unwrap_or((vdisplay::DEFAULT_WIDTH, vdisplay::DEFAULT_HEIGHT, vdisplay::DEFAULT_HZ))
}

/// Pure policy helper: decides whether an active privacy screen owned by
/// `owner_peer` should cancel its disconnect timer when `peer_id` connects.
pub(crate) fn should_cancel_grace(owner_peer: &str, connected_peer: &str) -> bool {
    !owner_peer.is_empty() && owner_peer == connected_peer
}

struct ActivePrivacy {
    owner_peer_id: String,
    /// Identifies the concrete connection that turned privacy on. A replaced or
    /// timed-out older session must never tear down a newer session's topology.
    owner_session_id: u64,
    /// `false` means the virtual desktop is still mirrored to the controller but
    /// the physical monitor and local input are active again.
    enabled: bool,
    had_physical: bool,
    target_vdisp_id: String,
    created_vdisp_id: Option<String>,
    saved_paths: Vec<DISPLAYCONFIG_PATH_INFO>,
    saved_modes: Vec<DISPLAYCONFIG_MODE_INFO>,
    icon_snap: Option<desktop_icons::Snapshot>,
    auto_guard_pause: Option<desktop_icons::AutoGuardPause>,
    input_blocker: Option<InputBlocker>,
    lock_failed: bool,
}

struct Inner {
    recovery_file: PathBuf,
    service: bool,
    vdisplay: Option<VirtualDisplayManager>,
    op_lock: Mutex<()>,
    state: Mutex<Option<ActivePrivacy>>,
    pending_lock_peer: Mutex<Option<String>>,
    grace_gen: AtomicU64,
}

#[derive(Clone)]
pub struct PrivacyController {
    inner: Arc<Inner>,
}

impl PrivacyController {
    pub fn new(key_path: PathBuf, service: bool, vdisplay: Option<VirtualDisplayManager>) -> Self {
        let recovery_file = recovery_path(&key_path);
        let ctrl = Self {
            inner: Arc::new(Inner {
                recovery_file,
                service,
                vdisplay,
                op_lock: Mutex::new(()),
                state: Mutex::new(None),
                pending_lock_peer: Mutex::new(None),
                grace_gen: AtomicU64::new(0),
            }),
        };
        if !cfg!(test) {
            ctrl.recover_if_needed();
        }
        ctrl
    }

    pub fn is_active(&self) -> bool {
        self.inner
            .state
            .lock()
            .unwrap()
            .as_ref()
            .is_some_and(|active| active.enabled)
    }

    fn has_virtual_session(&self) -> bool {
        self.inner.state.lock().unwrap().is_some()
    }

    /// Restores physical displays if a previous run exited uncleanly with privacy mode active.
    pub fn recover_if_needed(&self) {
        let path = &self.inner.recovery_file;
        if !path.exists() {
            return;
        }
        log!("privacy: found stale recovery file {}; restoring physical displays", path.display());
        let marker = std::fs::read_to_string(path)
            .ok()
            .and_then(|s| serde_json::from_str::<RecoveryMarker>(&s).ok());
        let pause = desktop_icons::pause_auto_guard();
        let mut recovered_icons = None;
        if let Some(m) = marker {
            recovered_icons = m.icon_snap;
            if m.had_physical {
                let paths = structs_from_hex::<DISPLAYCONFIG_PATH_INFO>(&m.paths_hex);
                let modes = structs_from_hex::<DISPLAYCONFIG_MODE_INFO>(&m.modes_hex);
                restore_display_config(paths.as_deref(), modes.as_deref());
                thread::sleep(Duration::from_millis(300));
            }
            if let (Some(cid), Some(vd)) = (m.created_vdisp_id, &self.inner.vdisplay) {
                let _ = vd.close_by_id(&cid);
            }
        } else {
            restore_display_config(None, None);
        }
        drop(pause);
        let _ = std::fs::remove_file(path);
        desktop_icons::schedule_restore_when_unlocked(recovered_icons, true);
    }

    /// Turns privacy screen ON: ensures 1 SudoVDA virtual display exists, saves
    /// the physical display layout + desktop icons + recovery marker, disables
    /// all physical display paths via `SetDisplayConfig`, and blocks local input.
    /// Returns the active virtual display's stable ID so capture can select it.
    pub fn enable(
        &self,
        peer_id: &str,
        peer_name: &str,
        session_spec: Option<VdisplaySpec>,
        session_id: u64,
    ) -> Result<String> {
        let _op = self.inner.op_lock.lock().unwrap();
        let mut resume_mirror = None;
        {
            let mut state = self.inner.state.lock().unwrap();
            match state.as_mut() {
                Some(active) if active.owner_peer_id == peer_id => {
                    // Same controller reconnecting: the newest session adopts the
                    // virtual desktop and becomes its owner.
                    if session_id >= active.owner_session_id {
                        active.owner_session_id = session_id;
                        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
                    }
                    if active.enabled {
                        return Ok(active.target_vdisp_id.clone());
                    }
                    // Privacy was turned off but the mirrored virtual desktop is
                    // still active. Re-arm the exclusive topology on the same
                    // session output instead of creating a second one.
                    resume_mirror = state.take();
                }
                Some(_) => {
                    bail!(
                        "{}",
                        tr("另一台设备正在使用隐私屏", "Privacy screen is already active for another controller")
                    );
                }
                None => {}
            }
        }
        if let Some(mut active) = resume_mirror {
            let Some(vd) = &self.inner.vdisplay else {
                *self.inner.state.lock().unwrap() = Some(active);
                bail!(
                    "{}",
                    tr("当前模式不支持虚拟屏与隐私屏", "Virtual display manager is unavailable in this mode")
                );
            };
            let all_vdisps = vd.list();
            let target_vd = all_vdisps
                .iter()
                .find(|display| display.id == active.target_vdisp_id)
                .cloned();
            let Some(target_vd) = target_vd else {
                *self.inner.state.lock().unwrap() = Some(active);
                bail!(
                    "{}",
                    tr("镜像虚拟屏已不存在", "The mirrored virtual display is no longer available")
                );
            };
            if session_locked(self.inner.service) {
                log!("privacy: re-enabling mirror while Windows is locked");
            }
            let _ = crate::desktop::follow();
            if let Err(error) = disable_physical_keep_virtual(&target_vd, &all_vdisps) {
                *self.inner.state.lock().unwrap() = Some(active);
                return Err(error);
            }
            active.enabled = true;
            active.input_blocker = InputBlocker::start();
            active.lock_failed = false;
            let target_id = active.target_vdisp_id.clone();
            *self.inner.state.lock().unwrap() = Some(active);
            self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
            log!("privacy: re-enabled on mirrored virtual display {}", target_id);
            return Ok(target_id);
        }
        // No privacy screen is active. Invalidate any stale grace timer that may
        // already be past its deadline check but has not taken the op lock yet.
        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);

        // A lock screen no longer blocks this attempt: the virtual output can be
        // prepared while Winlogon is up, and the service/SYSTEM helper is allowed
        // to apply the exclusive topology there. If the current process cannot
        // touch the secure desktop, SetDisplayConfig below returns an explicit
        // error and the half-created display is cleaned up.
        if session_locked(self.inner.service) {
            log!("privacy: enabling while Windows is locked; secure-desktop display switch may be restricted");
        }

        let Some(vd) = &self.inner.vdisplay else {
            bail!(
                "{}",
                tr("当前模式不支持虚拟屏与隐私屏", "Virtual display manager is unavailable in this mode")
            );
        };
        if vd.driver_state(true) != DriverState::Installed {
            bail!(
                "{}",
                tr(
                    "需要先安装虚拟屏驱动（SudoVDA）才能开启隐私屏",
                    "Install the virtual display driver (SudoVDA) first to enable privacy screen",
                )
            );
        }

        // 1. Capture current display topology & desktop icons BEFORE changing anything,
        //    then pause vdisplay's automatic icon guard so privacy owns the full icon lifecycle.
        let (saved_paths, saved_modes) = query_active_config()?;
        let existing_vdisps = vd.list();
        let phys_paths: Vec<&DISPLAYCONFIG_PATH_INFO> = saved_paths
            .iter()
            .filter(|p| !path_is_virtual(p, &existing_vdisps))
            .collect();
        let had_physical = !phys_paths.is_empty();
        let primary_spec = primary_physical_spec(&phys_paths, &saved_modes);
        let icon_snap = desktop_icons::capture_now();
        let auto_guard_pause = desktop_icons::pause_auto_guard();

        // 2. Reuse a matching virtual display or create one. A controller-supplied
        //    session spec wins so the remote picture matches the phone/tablet aspect
        //    ratio instead of inheriting the physical monitor's dimensions.
        let session_spec = session_spec.filter(|spec| {
            spec.width >= 640 && spec.height >= 480 && spec.hz >= 30
        });
        // Only an output that is active in the current topology can be handed to
        // `disable_physical_keep_virtual`. A leftover session output whose device
        // still exists but is no longer active (for example after a teardown that
        // restored the physical layout) would otherwise make the privacy switch
        // fail with "no active virtual output", leaving the host lit.
        let active_target = |display: &VirtualDisplayInfo| {
            saved_paths.iter().any(|path| {
                same_luid(path.targetInfo.adapterId, display.adapter_luid)
                    && path.targetInfo.id == display.target_id
            })
        };
        let existing = match session_spec {
            Some(spec) => existing_vdisps
                .iter()
                .filter(|display| {
                    display.width == spec.width
                        && display.height == spec.height
                        && display.hz.abs_diff(spec.hz) <= 1
                })
                .find(|display| active_target(display))
                .cloned(),
            None => existing_vdisps
                .iter()
                .find(|display| active_target(display))
                .cloned(),
        };
        // Drop stale session outputs from earlier privacy runs so they cannot
        // accumulate or be revived later. Their layout was already restored when
        // the owning privacy session ended, so closing them is side-effect free.
        if let Some(vd) = &self.inner.vdisplay {
            for stale in existing_vdisps.iter().filter(|display| {
                display.kind == DisplayKind::Session
                    && matches!(
                        &display.source,
                        DisplaySource::Remote { peer_id: owner, .. } if owner == peer_id
                    )
                    && !active_target(display)
            }) {
                if let Err(error) = vd.close_by_id_after_topology_restore(&stale.id) {
                    log!("privacy: closing stale session display {} failed: {error:#}", stale.id);
                }
            }
        }
        // Service sessions may be running on Winlogon rather than the user's
        // input desktop. Attach before creating the output so the secure
        // desktop sees the new virtual monitor and accepts the topology switch.
        let _ = crate::desktop::follow();
        let (target_vd, created_vdisp_id) = if let Some(existing) = existing {
            // Session outputs are privacy-owned, so tear them down with the
            // session even when this run adopted them instead of creating them.
            let owned = (existing.kind == DisplayKind::Session).then(|| existing.id.clone());
            (existing, owned)
        } else {
            let (w, h, hz, dpi, kind) = privacy_virtual_spec(session_spec, primary_spec);
            let info = vd.add_remote(peer_id, peer_name, kind, w, h, hz, dpi)?;
            let id = info.id.clone();
            (info, Some(id))
        };

        // 3. Persist recovery marker BEFORE disabling physical monitors.
        let marker = RecoveryMarker {
            version: 1,
            had_physical,
            created_vdisp_id: created_vdisp_id.clone(),
            paths_hex: structs_to_hex(&saved_paths),
            modes_hex: structs_to_hex(&saved_modes),
            icon_snap: icon_snap.clone(),
        };
        if let Ok(json) = serde_json::to_vec(&marker) {
            let _ = crate::store::write_atomic(&self.inner.recovery_file, &json);
        }

        // 4. Disable physical displays via CCD (without SDC_SAVE_TO_DATABASE).
        let same_geometry =
            target_vd.width as u32 == primary_spec.0 && target_vd.height as u32 == primary_spec.1;
        if had_physical {
            let _ = crate::desktop::follow();
            let all_vdisps = vd.list();
            if let Err(e) = disable_physical_keep_virtual(&target_vd, &all_vdisps) {
                let _ = std::fs::remove_file(&self.inner.recovery_file);
                if let Some(cid) = &created_vdisp_id {
                    let _ = vd.close_by_id(cid);
                }
                drop(auto_guard_pause);
                desktop_icons::schedule_restore_when_unlocked(icon_snap, true);
                return Err(e);
            }
            let dpi_ok = if primary_spec.3 > 0 && (created_vdisp_id.is_some() || same_geometry) {
                // Windows CCD stores DPI scale per topology; re-apply the primary physical
                // display's DPI on the now-sole virtual display so Explorer does not rescale
                // the desktop icon grid by 100% <-> 175%.
                apply_virtual_dpi(&target_vd, primary_spec.3)
            } else {
                true
            };
            if same_geometry && dpi_ok {
                // Keep icons in their original grid cells while working in privacy mode too.
                desktop_icons::schedule_restore_when_unlocked(icon_snap.clone(), false);
            }
        }

        // 5. Block physical local mouse & keyboard while allowing injected remote input.
        let blocker = InputBlocker::start();
        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
        let target_id = target_vd.id.clone();
        *self.inner.state.lock().unwrap() = Some(ActivePrivacy {
            owner_peer_id: peer_id.to_string(),
            owner_session_id: session_id,
            enabled: true,
            had_physical,
            target_vdisp_id: target_id.clone(),
            created_vdisp_id,
            saved_paths,
            saved_modes,
            icon_snap,
            auto_guard_pause: Some(auto_guard_pause),
            input_blocker: blocker,
            lock_failed: false,
        });
        log!(
            "privacy: enabled (virtual={} {}, primary={}x{}@{}Hz dpi={}%, had_physical={had_physical})",
            target_vd.device_name,
            target_vd.id,
            primary_spec.0,
            primary_spec.1,
            primary_spec.2,
            primary_spec.3
        );
        Ok(target_id)
    }

    /// Creates the session virtual display in mirror-only mode: the physical
    /// desktop stays visible and usable, while the virtual output presents the
    /// same desktop at the controller's resolution. Enabling privacy later
    /// reuses this display and only hides the physical path.
    pub fn start_mirror(
        &self,
        peer_id: &str,
        peer_name: &str,
        spec: VdisplaySpec,
        session_id: u64,
    ) -> Result<String> {
        let _op = self.inner.op_lock.lock().unwrap();
        if let Some(active) = self.inner.state.lock().unwrap().as_mut() {
            if active.owner_peer_id == peer_id {
                if session_id >= active.owner_session_id {
                    active.owner_session_id = session_id;
                    self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
                }
                return Ok(active.target_vdisp_id.clone());
            }
            bail!(
                "{}",
                tr("另一台设备正在使用虚拟屏", "A virtual display is already in use by another controller")
            );
        }
        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);

        let Some(vd) = &self.inner.vdisplay else {
            bail!(
                "{}",
                tr("当前模式不支持虚拟屏", "Virtual display manager is unavailable in this mode")
            );
        };
        if vd.driver_state(true) != DriverState::Installed {
            bail!(
                "{}",
                tr("对方尚未安装虚拟屏驱动", "The virtual display driver is not installed on the host")
            );
        }
        let (w, h, hz) = vdisplay::validate_spec(spec.width, spec.height, spec.hz)?;
        let (saved_paths, saved_modes) = query_active_config()?;
        let previous_vdisps = vd.list();
        let had_physical = saved_paths
            .iter()
            .any(|path| !path_is_virtual(path, &previous_vdisps));
        if !had_physical {
            bail!(
                "{}",
                tr("没有可复制的主显示器", "There is no physical display to mirror")
            );
        }
        let icon_snap = desktop_icons::capture_now();
        let auto_guard_pause = desktop_icons::pause_auto_guard();
        // A service helper may create this from Winlogon. Attach the topology
        // thread to the active input desktop before the virtual output and its
        // clone group appear, so the display switch is not rejected on the lock
        // screen.
        let _ = crate::desktop::follow();
        let info = match vd.add_remote(
            peer_id,
            peer_name,
            DisplayKind::Session,
            w,
            h,
            hz,
            100,
        ) {
            Ok(info) => info,
            Err(error) => {
                drop(auto_guard_pause);
                return Err(error);
            }
        };
        let target_id = info.id.clone();
        let created_vdisp_id = target_id.clone();
        let source = match capture_virtual_mirror(&info) {
            Some(source) => source,
            None => {
                let _ = restore_display_config(Some(&saved_paths), Some(&saved_modes));
                let _ = vd.close_by_id_after_topology_restore(&created_vdisp_id);
                drop(auto_guard_pause);
                bail!(
                    "{}",
                    tr("无法读取新建虚拟屏的显示模式", "Could not read the new virtual display's mode")
                );
            }
        };
        if let Err(error) =
            apply_primary_clone_with_virtual(&saved_paths, &saved_modes, &source)
        {
            let _ = restore_display_config(Some(&saved_paths), Some(&saved_modes));
            let _ = vd.close_by_id_after_topology_restore(&created_vdisp_id);
            drop(auto_guard_pause);
            return Err(error);
        }
        let marker = RecoveryMarker {
            version: 1,
            had_physical: true,
            created_vdisp_id: Some(created_vdisp_id.clone()),
            paths_hex: structs_to_hex(&saved_paths),
            modes_hex: structs_to_hex(&saved_modes),
            icon_snap: icon_snap.clone(),
        };
        if let Ok(json) = serde_json::to_vec(&marker) {
            let _ = crate::store::write_atomic(&self.inner.recovery_file, &json);
        }
        *self.inner.state.lock().unwrap() = Some(ActivePrivacy {
            owner_peer_id: peer_id.to_string(),
            owner_session_id: session_id,
            enabled: false,
            had_physical: true,
            target_vdisp_id: target_id.clone(),
            created_vdisp_id: Some(created_vdisp_id),
            saved_paths,
            saved_modes,
            icon_snap,
            auto_guard_pause: Some(auto_guard_pause),
            input_blocker: None,
            lock_failed: false,
        });
        log!(
            "privacy: mirror-only session started (virtual={} {}, {}x{}@{}Hz)",
            info.device_name,
            target_id,
            w,
            h,
            hz
        );
        Ok(target_id)
    }

    /// Turns privacy screen OFF.
    /// - `lock_first = false`: active turn-off by controller (restores directly).
    /// - `lock_first = true`: disconnect grace expired / forced stop — locks Windows
    ///   FIRST so the unlocked desktop is never exposed on the physical monitor.
    pub fn disable(&self, lock_first: bool) -> Result<()> {
        let _op = self.inner.op_lock.lock().unwrap();
        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
        self.disable_locked(None, lock_first, false).map(|_| ())
    }

    /// Disables privacy only when `session_id` still owns it. Used by a session
    /// that is ending: after a fast reconnect the newer session owns the active
    /// topology, and this call must not restore physical displays underneath it.
    pub fn disable_for_session(&self, session_id: u64, lock_first: bool) -> Result<bool> {
        let _op = self.inner.op_lock.lock().unwrap();
        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
        self.disable_locked(Some(session_id), lock_first, false)
            .map(|result| result.0)
    }

    /// Turns the privacy screen off without ending the virtual session. The
    /// physical monitor is restored, then kept in a clone group with the
    /// session virtual output at the controller's resolution. Returns the
    /// virtual display id when the mirrored topology was applied.
    pub fn disable_for_session_to_mirror(
        &self,
        session_id: u64,
    ) -> Result<(bool, Option<String>)> {
        let _op = self.inner.op_lock.lock().unwrap();
        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
        self.disable_locked(Some(session_id), false, true)
    }

    /// Grace-timer variant: re-checks the generation under the operation lock so
    /// a reconnect that just re-enabled privacy is never torn down by an older
    /// disconnect timer.
    fn disable_after_grace(&self, epoch: u64, owner_session: u64, lock_first: bool) -> Result<bool> {
        let _op = self.inner.op_lock.lock().unwrap();
        if self.inner.grace_gen.load(Ordering::SeqCst) != epoch {
            return Ok(false);
        }
        self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
        self.disable_locked(Some(owner_session), lock_first, false)
            .map(|result| result.0)
    }

    /// Takes the active privacy state only when it is still owned by
    /// `owner_session` (or unconditionally for `None`). The ownership check and
    /// the take happen under the same state lock: a fast reconnect that adopts
    /// the privacy screen between an older session's check and teardown can no
    /// longer have its display topology pulled out from under it.
    fn take_owned(&self, owner_session: Option<u64>) -> Option<ActivePrivacy> {
        let mut state = self.inner.state.lock().unwrap();
        let owned = match (state.as_ref(), owner_session) {
            (Some(active), Some(session)) => active.owner_session_id == session,
            (Some(_), None) => true,
            (None, _) => false,
        };
        if owned { state.take() } else { None }
    }

    fn disable_locked(
        &self,
        owner_session: Option<u64>,
        lock_first: bool,
        keep_mirror: bool,
    ) -> Result<(bool, Option<String>)> {
        let Some(mut active) = self.take_owned(owner_session) else {
            return Ok((false, None));
        };
        let lock_first = lock_first && active.enabled;
        log!("privacy: disabling (lock_first={lock_first}, had_physical={})", active.had_physical);

        // A SYSTEM helper can switch topology while the secure desktop is active, so
        // it locks first and never exposes the desktop. An interactive user process
        // cannot call SetDisplayConfig on Winlogon: locking first there would leave
        // the physical panel dark for the whole lock screen, which users report as
        // "both screens black". Restore first there, then lock immediately.
        let lock_after_restore = lock_first && !self.inner.service;
        if lock_first && !lock_after_restore {
            let locked = lock_workstation_and_wait(self.inner.service);
            if active.had_physical && !locked {
                log!("privacy: could not confirm the workstation lock; retrying in the background");
                active.lock_failed = true;
                let owner = active.owner_session_id;
                *self.inner.state.lock().unwrap() = Some(active);
                self.schedule_lock_retry(owner);
                bail!(
                    "{}",
                    tr(
                        "未确认 Windows 已锁定，物理屏保持关闭",
                        "Could not confirm the Windows lock; physical displays remain off",
                    )
                );
            }
            // In service mode (SYSTEM), attach this thread to the active input desktop
            // (Winlogon) so SetDisplayConfig succeeds directly on the lock screen.
            let _ = crate::desktop::follow();
        }

        // Stop local physical input blocking before restoring displays.
        drop(active.input_blocker.take());

        let mirror_source = if keep_mirror && active.had_physical {
            // Capture the virtual target from the topology that is active right
            // now. `saved_paths` was captured before privacy mode and therefore
            // normally contains physical outputs only; looking for the virtual
            // path there made every privacy-off request fall back to a full
            // teardown instead of the requested mirror topology.
            let vdisps = self.inner.vdisplay.as_ref().map(|vd| vd.list()).unwrap_or_default();
            vdisps
                .iter()
                .find(|display| display.id == active.target_vdisp_id)
                .and_then(capture_virtual_mirror)
        } else {
            None
        };

        let mut restored = true;
        if active.had_physical {
            restored = restore_display_config(Some(&active.saved_paths), Some(&active.saved_modes));
            // Give Windows a brief moment to settle physical display outputs before removing virtual display.
            thread::sleep(Duration::from_millis(300));
        } else {
            // The snapshot can be virtual-only when a previous session ended
            // uncleanly and left its privacy topology active. Restoring that
            // snapshot would remove the last display and leave the host black,
            // so fall back to Windows' persistent CCD topology instead.
            let vdisps = self.inner.vdisplay.as_ref().map(|vd| vd.list()).unwrap_or_default();
            let saved_has_physical = active
                .saved_paths
                .iter()
                .any(|path| !path_is_virtual(path, &vdisps));
            if !active.saved_paths.is_empty() && !saved_has_physical {
                log!("privacy: saved layout has no physical output; restoring CCD database topology");
                restored = restore_display_config(None, None);
                thread::sleep(Duration::from_millis(300));
            }
        }

        // If the physical layout could not be restored, keep the session virtual
        // output alive: removing it while the physical outputs are still off would
        // leave the host with no display at all.
        let defer_restore = !restored && active.had_physical;
        if keep_mirror && !defer_restore {
            let mirrored = if active.had_physical {
                match &mirror_source {
                    Some(source) => match apply_primary_clone_with_virtual(
                        &active.saved_paths,
                        &active.saved_modes,
                        source,
                    ) {
                        Ok(()) => true,
                        Err(error) => {
                            log!("privacy: keeping a mirrored virtual desktop failed: {error:#}");
                            false
                        }
                    },
                    None => false,
                }
            } else {
                // The host is headless; the same virtual output is already the
                // only display, so there is nothing to clone.
                true
            };
            if mirrored {
                let target_id = active.target_vdisp_id.clone();
                active.enabled = false;
                active.lock_failed = false;
                // Keep `auto_guard_pause`, `saved_paths`, `saved_modes` and the
                // recovery marker: a later reconnect can re-enable privacy on the
                // same display, and a full teardown still restores the original
                // physical layout.
                *self.inner.state.lock().unwrap() = Some(active);
                log!(
                    "privacy: disabled, physical display restored and cloned with virtual display {target_id}"
                );
                return Ok((true, Some(target_id)));
            }
        }
        let auto_vdisp_id = active.created_vdisp_id.take();
        // Keep `active.auto_guard_pause` held across `close_by_id` so vdisplay does not
        // capture mid-transition icon positions or schedule a competing restore.
        if !defer_restore
            && let (Some(cid), Some(vd)) = (auto_vdisp_id.as_deref(), &self.inner.vdisplay)
            && let Err(e) = vd.close_by_id_after_topology_restore(cid)
        {
            log!("privacy: closing auto-created virtual display {cid} failed: {e:#}");
        }

        let _ = std::fs::remove_file(&self.inner.recovery_file);

        if defer_restore {
            // Non-service mode on Winlogon cannot call SetDisplayConfig directly; retry
            // as soon as the user desktop returns, then restore desktop icons.
            let saved_paths = active.saved_paths;
            let saved_modes = active.saved_modes;
            let icon_snap = active.icon_snap.take();
            let pause = active.auto_guard_pause.take();
            let ctrl = self.clone();
            let retry_vd = self.inner.vdisplay.clone();
            let _ = thread::Builder::new().name("privacy-unlock-restore".into()).spawn(move || {
                let deadline = Instant::now() + Duration::from_secs(300);
                while Instant::now() < deadline {
                    // A newer privacy session may already own the topology; never
                    // restore physical displays underneath it.
                    if ctrl.is_active() {
                        drop(pause);
                        return;
                    }
                    if crate::desktop::user_desktop_shown() {
                        let _ = restore_display_config(Some(&saved_paths), Some(&saved_modes));
                        if let (Some(cid), Some(vd)) = (auto_vdisp_id.as_deref(), retry_vd.as_ref()) {
                            let _ = vd.close_by_id_after_topology_restore(cid);
                        }
                        drop(pause);
                        desktop_icons::schedule_restore_when_unlocked(icon_snap, false);
                        return;
                    }
                    thread::sleep(Duration::from_millis(500));
                }
                drop(pause);
            });
        } else {
            drop(active.auto_guard_pause.take());
            desktop_icons::schedule_restore_when_unlocked(active.icon_snap.take(), true);
        }

        if lock_after_restore && !lock_workstation_and_wait(self.inner.service) {
            log!("privacy: could not confirm the workstation lock after restoring displays");
            self.schedule_plain_lock_retry();
        }

        log!("privacy: disabled and displays restored");
        Ok((true, None))
    }

    /// Retries locking while privacy stays enabled. Used when a service-mode
    /// teardown could not confirm the lock screen; once it succeeds the normal
    /// teardown path restores the physical topology.
    fn schedule_lock_retry(&self, owner_session: u64) {
        let ctrl = self.clone();
        let _ = thread::Builder::new().name("privacy-lock-retry".into()).spawn(move || {
            let deadline = Instant::now() + Duration::from_secs(30);
            while Instant::now() < deadline {
                thread::sleep(Duration::from_secs(2));
                let still_ours = ctrl
                    .inner
                    .state
                    .lock()
                    .unwrap()
                    .as_ref()
                    .is_some_and(|active| active.owner_session_id == owner_session);
                if !still_ours {
                    return;
                }
                if lock_workstation_and_wait(ctrl.inner.service) {
                    let _ = ctrl.disable_for_session(owner_session, false);
                    return;
                }
            }
            // Do not leave the host dark forever if the lock screen never
            // confirms: restore the physical desktop instead.
            log!("privacy: lock retry window expired; restoring displays");
            let _ = ctrl.disable_for_session(owner_session, false);
        });
    }

    fn schedule_plain_lock_retry(&self) {
        let service = self.inner.service;
        let _ = thread::Builder::new().name("privacy-lock-only-retry".into()).spawn(move || {
            let deadline = Instant::now() + Duration::from_secs(30);
            while Instant::now() < deadline {
                thread::sleep(Duration::from_secs(2));
                if lock_workstation_and_wait(service) {
                    return;
                }
            }
        });
    }

    pub fn protected_display(&self) -> Option<String> {
        self.inner.state.lock().unwrap().as_ref().map(|a| a.target_vdisp_id.clone())
    }

    pub fn lock_error(&self) -> String {
        if self.inner.state.lock().unwrap().as_ref().is_some_and(|a| a.lock_failed) {
            tr("上次断开后未能确认锁屏，隐私屏仍开启", "Windows lock was not confirmed after disconnect. Privacy screen remains on.").into()
        } else { String::new() }
    }

    /// Called when `peer_id` connects: cancels any pending disconnect grace timer
    /// if owned by `peer_id`. Returns `true` if privacy is active for this peer.
    pub fn on_peer_connected(&self, peer_id: &str, session_id: u64) -> bool {
        {
            let mut pending = self.inner.pending_lock_peer.lock().unwrap();
            if pending.as_deref().is_some_and(|p| should_cancel_grace(p, peer_id)) {
                *pending = None;
                self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
            }
        }
        let mut state = self.inner.state.lock().unwrap();
        let active_for_peer = state
            .as_mut()
            .filter(|a| should_cancel_grace(&a.owner_peer_id, peer_id))
            .map(|active| {
                // The newest connection from the same controller takes ownership so
                // a later disconnect of an older session cannot disable privacy.
                if session_id > active.owner_session_id {
                    active.owner_session_id = session_id;
                }
            })
            .is_some();
        let enabled = state.as_ref().is_some_and(|active| active.enabled);
        if active_for_peer {
            self.inner.grace_gen.fetch_add(1, Ordering::SeqCst);
            log!(
                "privacy: owner peer reconnected within grace period; keeping {} active",
                if enabled { "privacy screen" } else { "mirrored virtual display" }
            );
        }
        active_for_peer && enabled
    }

    /// Locks the host workstation when `peer_id` disconnects with "lock on disconnect"
    /// enabled (without privacy screen active). Cancels if `peer_id` reconnects within `grace`.
    pub fn lock_on_disconnect(&self, peer_id: &str, grace: Duration) {
        if self.is_active() {
            return;
        }
        *self.inner.pending_lock_peer.lock().unwrap() = Some(peer_id.to_string());
        let epoch = self.inner.grace_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let ctrl = self.clone();
        if grace.is_zero() {
            log!("privacy: lock-on-disconnect enabled and session closed cleanly; locking workstation");
            let _ = thread::Builder::new().name("disconnect-lock".into()).spawn(move || {
                if ctrl.inner.grace_gen.load(Ordering::SeqCst) != epoch {
                    return;
                }
                *ctrl.inner.pending_lock_peer.lock().unwrap() = None;
                let _ = lock_workstation_and_wait(ctrl.inner.service);
            });
            return;
        }
        log!(
            "privacy: lock-on-disconnect enabled; waiting {} s for reconnect before locking workstation",
            grace.as_secs()
        );
        let _ = thread::Builder::new().name("disconnect-lock-grace".into()).spawn(move || {
            let deadline = Instant::now() + grace;
            while Instant::now() < deadline {
                if ctrl.inner.grace_gen.load(Ordering::SeqCst) != epoch {
                    return;
                }
                thread::sleep(Duration::from_millis(200));
            }
            if ctrl.inner.grace_gen.load(Ordering::SeqCst) != epoch {
                return;
            }
            *ctrl.inner.pending_lock_peer.lock().unwrap() = None;
            log!("privacy: disconnect-lock grace elapsed; locking workstation");
            let _ = lock_workstation_and_wait(ctrl.inner.service);
        });
    }

    /// Called when `peer_id` has no remaining active desktop sessions:
    /// - `grace.is_zero()`: viewer intentionally closed the session, so lock
    ///   Windows and restore physical displays immediately without waiting.
    /// - `grace > 0`: wait `grace` for reconnect before locking and restoring
    ///   physical displays (`TIMEOUT_RECONNECT_GRACE` after QUIC idle timeout,
    ///   `RECONNECT_GRACE` for other unexpected drops / route switches).
    pub fn on_peer_disconnected(&self, peer_id: &str, session_id: u64, grace: Duration, lock_on_disconnect: bool) {
        let owned = self
            .inner
            .state
            .lock()
            .unwrap()
            .as_ref()
            .filter(|a| a.owner_peer_id == peer_id && a.owner_session_id == session_id)
            .map(|a| a.enabled);
        let Some(privacy_enabled) = owned else {
            return;
        };
        let lock_first = privacy_enabled || lock_on_disconnect;
        let epoch = self.inner.grace_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let ctrl = self.clone();
        if grace.is_zero() {
            log!("privacy: owner peer closed session cleanly; locking workstation and restoring physical displays");
            let _ = thread::Builder::new().name("privacy-disconnect".into()).spawn(move || {
                if ctrl.inner.grace_gen.load(Ordering::SeqCst) != epoch {
                    return;
                }
                let _ = ctrl.disable_after_grace(epoch, session_id, lock_first);
            });
            return;
        }
        log!(
            "privacy: owner peer disconnected; waiting {} s for reconnect before locking & restoring",
            grace.as_secs()
        );
        let _ = thread::Builder::new().name("privacy-grace".into()).spawn(move || {
            let deadline = Instant::now() + grace;
            while Instant::now() < deadline {
                if ctrl.inner.grace_gen.load(Ordering::SeqCst) != epoch {
                    return;
                }
                thread::sleep(Duration::from_millis(200));
            }
            if ctrl.inner.grace_gen.load(Ordering::SeqCst) != epoch {
                return;
            }
            log!("privacy: reconnect grace elapsed; locking workstation and restoring physical displays");
            let _ = ctrl.disable_after_grace(epoch, session_id, lock_first);
        });
    }

    /// Called when the host explicitly disconnects or revokes the active controller.
    pub fn on_host_disconnect(&self) {
        if self.has_virtual_session() {
            let _ = self.disable(true);
        }
    }

    /// Called when the node/service stops. On OS shutdown/reboot (`os_shutdown`),
    /// restores displays and removes the recovery marker without locking.
    pub fn shutdown(&self, os_shutdown: bool) {
        if self.has_virtual_session() {
            let _ = self.disable(!os_shutdown);
        }
    }
}

fn query_active_config() -> Result<(Vec<DISPLAYCONFIG_PATH_INFO>, Vec<DISPLAYCONFIG_MODE_INFO>)> {
    unsafe {
        let flags = QDC_ONLY_ACTIVE_PATHS | QDC_VIRTUAL_MODE_AWARE;
        let mut path_count = 0u32;
        let mut mode_count = 0u32;
        let rc = GetDisplayConfigBufferSizes(flags, &mut path_count, &mut mode_count);
        if rc != ERROR_SUCCESS {
            bail!("GetDisplayConfigBufferSizes failed: {rc:?}");
        }
        let mut paths = vec![DISPLAYCONFIG_PATH_INFO::default(); path_count as usize];
        let mut modes = vec![DISPLAYCONFIG_MODE_INFO::default(); mode_count as usize];
        let rc = QueryDisplayConfig(
            flags,
            &mut path_count,
            paths.as_mut_ptr(),
            &mut mode_count,
            modes.as_mut_ptr(),
            None,
        );
        if rc != ERROR_SUCCESS {
            bail!("QueryDisplayConfig failed: {rc:?}");
        }
        paths.truncate(path_count as usize);
        modes.truncate(mode_count as usize);
        Ok((paths, modes))
    }
}

fn source_device_name(path: &DISPLAYCONFIG_PATH_INFO) -> Option<String> {
    unsafe {
        let mut src_name = DISPLAYCONFIG_SOURCE_DEVICE_NAME {
            header: DISPLAYCONFIG_DEVICE_INFO_HEADER {
                r#type: DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME,
                size: size_of::<DISPLAYCONFIG_SOURCE_DEVICE_NAME>() as u32,
                adapterId: path.sourceInfo.adapterId,
                id: path.sourceInfo.id,
            },
            ..Default::default()
        };
        if DisplayConfigGetDeviceInfo(&mut src_name.header) != ERROR_SUCCESS.0 as i32 {
            return None;
        }
        let len = src_name
            .viewGdiDeviceName
            .iter()
            .position(|&c| c == 0)
            .unwrap_or(src_name.viewGdiDeviceName.len());
        Some(String::from_utf16_lossy(&src_name.viewGdiDeviceName[..len]))
    }
}

fn path_is_virtual(path: &DISPLAYCONFIG_PATH_INFO, vdisps: &[VirtualDisplayInfo]) -> bool {
    // Match the output identity, not the GDI name. In a Windows clone group the
    // physical and virtual outputs can both be named `\\.\DISPLAY1`; treating a
    // physical path as virtual here would make privacy mode "disable" a display
    // it never removed and leave the local panel lit.
    vdisps
        .iter()
        .any(|v| same_luid(v.adapter_luid, path.targetInfo.adapterId) && v.target_id == path.targetInfo.id)
}

fn primary_physical_spec(
    phys_paths: &[&DISPLAYCONFIG_PATH_INFO],
    modes: &[DISPLAYCONFIG_MODE_INFO],
) -> (u32, u32, u32, u16) {
    let mut fallback = (0u32, 0u32, 60u32, 0u16);
    for p in phys_paths {
        let idx = path_source_mode_idx(p);
        let (w, h, pos) = if let Some(idx) = idx
            && idx < modes.len()
            && modes[idx].infoType == DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE
        {
            let sm = unsafe { modes[idx].Anonymous.sourceMode };
            (sm.width, sm.height, sm.position)
        } else {
            (0, 0, POINTL { x: 1, y: 1 })
        };
        let hz = source_device_name(p)
            .and_then(|name| {
                let mut dm = DEVMODEW { dmSize: size_of::<DEVMODEW>() as u16, ..Default::default() };
                unsafe { EnumDisplaySettingsW(&HSTRING::from(name), ENUM_CURRENT_SETTINGS, &mut dm) }
                    .as_bool()
                    .then_some(crate::monitors::normalize_refresh_hz(dm.dmDisplayFrequency) as u32)
            })
            .unwrap_or(60);
        let dpi = vdisplay::query_monitor_dpi(p.sourceInfo.adapterId, p.sourceInfo.id).unwrap_or(0);
        if pos.x == 0 && pos.y == 0 && w > 0 && h > 0 {
            return (w, h, hz, dpi);
        }
        if fallback.0 == 0 && w > 0 && h > 0 {
            fallback = (w, h, hz, dpi);
        }
    }
    fallback
}

#[derive(Clone)]
struct VirtualMirrorSource {
    path: DISPLAYCONFIG_PATH_INFO,
    target_mode: DISPLAYCONFIG_MODE_INFO,
    width: u32,
    height: u32,
}

fn path_supports_virtual_mode(path: &DISPLAYCONFIG_PATH_INFO) -> bool {
    (path.flags & DISPLAYCONFIG_PATH_SUPPORT_VIRTUAL_MODE) != 0
}

fn source_mode_idx(path: &DISPLAYCONFIG_PATH_INFO) -> u32 {
    unsafe {
        if path_supports_virtual_mode(path) {
            (path.sourceInfo.Anonymous.Anonymous._bitfield >> 16) & 0xffff
        } else {
            path.sourceInfo.Anonymous.modeInfoIdx
        }
    }
}

fn path_source_mode_idx(path: &DISPLAYCONFIG_PATH_INFO) -> Option<usize> {
    let idx = source_mode_idx(path);
    (idx != DISPLAYCONFIG_PATH_SOURCE_MODE_IDX_INVALID && idx != DISPLAYCONFIG_PATH_MODE_IDX_INVALID)
        .then_some(idx as usize)
}

fn target_mode_idx(path: &DISPLAYCONFIG_PATH_INFO) -> u32 {
    unsafe {
        if path_supports_virtual_mode(path) {
            (path.targetInfo.Anonymous.Anonymous._bitfield >> 16) & 0xffff
        } else {
            path.targetInfo.Anonymous.modeInfoIdx
        }
    }
}

fn path_target_mode_idx(path: &DISPLAYCONFIG_PATH_INFO) -> Option<usize> {
    let idx = target_mode_idx(path);
    (idx != DISPLAYCONFIG_PATH_TARGET_MODE_IDX_INVALID && idx != DISPLAYCONFIG_PATH_MODE_IDX_INVALID)
        .then_some(idx as usize)
}

/// Selects a source mode for a virtual-mode-aware path. A specified source
/// mode is implicitly cloned when two paths use equivalent source modes at the
/// same desktop position, so the clone group id must be left invalid.
fn set_source_mode_for_clone(path: &mut DISPLAYCONFIG_PATH_INFO, idx: usize) {
    if path_supports_virtual_mode(path) {
        path.sourceInfo.Anonymous.Anonymous._bitfield =
            ((idx as u32 & 0xffff) << 16) | DISPLAYCONFIG_PATH_CLONE_GROUP_INVALID;
    } else {
        path.sourceInfo.Anonymous.modeInfoIdx = idx as u32;
    }
}

/// Selects a target mode for a path. Virtual-mode-aware paths store the target
/// mode index in the high 16 bits and the desktop-image index in the low bits.
fn set_target_mode_for_clone(path: &mut DISPLAYCONFIG_PATH_INFO, idx: usize) {
    if path_supports_virtual_mode(path) {
        path.targetInfo.Anonymous.Anonymous._bitfield =
            ((idx as u32 & 0xffff) << 16) | DISPLAYCONFIG_PATH_DESKTOP_IMAGE_IDX_INVALID;
    } else {
        path.targetInfo.Anonymous.modeInfoIdx = idx as u32;
    }
}

/// Invalidates a virtual-mode-aware path's desktop-image index while preserving
/// its target mode index. Windows requires the desktop image to be recomputed
/// after a source mode's size changes.
fn invalidate_desktop_image_idx(path: &mut DISPLAYCONFIG_PATH_INFO) {
    if path_supports_virtual_mode(path) {
        let target_bits = unsafe { path.targetInfo.Anonymous.Anonymous._bitfield };
        path.targetInfo.Anonymous.Anonymous._bitfield =
            (target_bits & 0xffff_0000) | DISPLAYCONFIG_PATH_DESKTOP_IMAGE_IDX_INVALID;
    }
}

/// Captures the active virtual output's target mode before the physical
/// topology is restored. That target mode is later appended to the restored
/// configuration while the virtual path receives an equivalent copy of the
/// primary desktop's source mode, making Windows clone the primary desktop onto
/// the virtual monitor.
fn capture_virtual_mirror(target: &VirtualDisplayInfo) -> Option<VirtualMirrorSource> {
    let (paths, modes) = query_active_config().ok()?;
    let path = paths.iter().find(|path| {
        same_luid(path.targetInfo.adapterId, target.adapter_luid)
            && path.targetInfo.id == target.target_id
            && (path.flags & DISPLAYCONFIG_PATH_ACTIVE) != 0
    })?;
    let target_idx = path_target_mode_idx(path)?;
    let mode = modes.get(target_idx)?;
    if mode.infoType != DISPLAYCONFIG_MODE_INFO_TYPE_TARGET {
        return None;
    }
    let target_mode = unsafe { mode.Anonymous.targetMode };
    let width = target_mode.targetVideoSignalInfo.activeSize.cx as u32;
    let height = target_mode.targetVideoSignalInfo.activeSize.cy as u32;
    if width == 0 || height == 0 {
        return None;
    }
    Some(VirtualMirrorSource {
        path: *path,
        target_mode: *mode,
        width,
        height,
    })
}

/// Builds a CCD configuration with the original physical layout plus the
/// session virtual output. The virtual path copies the primary display's source
/// mode values into its own mode-info record, while its target keeps the
/// controller's resolution. `SDC_ALLOW_CHANGES` lets Windows choose a
/// compatible physical target mode and GPU-scale it.
fn build_mirrored_config(
    saved_paths: &[DISPLAYCONFIG_PATH_INFO],
    saved_modes: &[DISPLAYCONFIG_MODE_INFO],
    virtual_source: &VirtualMirrorSource,
) -> Result<(Vec<DISPLAYCONFIG_PATH_INFO>, Vec<DISPLAYCONFIG_MODE_INFO>)> {
    let mut paths = saved_paths.to_vec();
    let mut modes = saved_modes.to_vec();
    // Privacy can be disabled from a snapshot that already contains this
    // session's mirrored virtual path. Remove that path before appending the
    // fresh clone entry; otherwise SetDisplayConfig receives two paths for the
    // same target and may keep streaming the physical source instead.
    paths.retain(|path| {
        !(same_luid(path.targetInfo.adapterId, virtual_source.path.targetInfo.adapterId)
            && path.targetInfo.id == virtual_source.path.targetInfo.id)
    });
    let (primary, primary_source_idx) = paths
        .iter()
        .enumerate()
        .filter(|(_, path)| (path.flags & DISPLAYCONFIG_PATH_ACTIVE) != 0)
        .find_map(|(path_index, path)| {
            let source_idx = path_source_mode_idx(path)?;
            let mode = modes.get(source_idx)?;
            if mode.infoType != DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE {
                return None;
            }
            let position = unsafe { mode.Anonymous.sourceMode.position };
            (position.x == 0 && position.y == 0).then_some((path_index, source_idx))
        })
        .ok_or_else(|| anyhow!("no primary display source mode to clone"))?;

    if virtual_source.width == 0 || virtual_source.height == 0 {
        bail!("virtual display has no target mode to clone");
    }

    // The clone group's desktop is the virtual target's resolution. The
    // physical primary keeps its native target mode and scales this desktop.
    let primary_mode = unsafe { &mut modes[primary_source_idx].Anonymous.sourceMode };
    primary_mode.width = virtual_source.width;
    primary_mode.height = virtual_source.height;
    primary_mode.position = POINTL { x: 0, y: 0 };
    paths[primary].targetInfo.scaling = DISPLAYCONFIG_SCALING_ASPECTRATIOCENTEREDMAX;
    invalidate_desktop_image_idx(&mut paths[primary]);

    // A source mode record belongs to exactly one source. The virtual path is
    // on another adapter/source, so copy the resized primary mode into its own
    // record instead of sharing the physical source's mode-info index.
    let virtual_source_idx = modes.len();
    let mut virtual_source_mode = modes[primary_source_idx];
    virtual_source_mode.id = virtual_source.path.sourceInfo.id;
    virtual_source_mode.adapterId = virtual_source.path.sourceInfo.adapterId;
    modes.push(virtual_source_mode);

    let virtual_target_idx = modes.len();
    let mut virtual_mode = virtual_source.target_mode;
    virtual_mode.id = virtual_source.path.targetInfo.id;
    virtual_mode.adapterId = virtual_source.path.targetInfo.adapterId;
    modes.push(virtual_mode);

    let mut virtual_path = virtual_source.path;
    virtual_path.flags |= DISPLAYCONFIG_PATH_ACTIVE;
    set_source_mode_for_clone(&mut virtual_path, virtual_source_idx);
    set_target_mode_for_clone(&mut virtual_path, virtual_target_idx);
    virtual_path.targetInfo.scaling = DISPLAYCONFIG_SCALING_IDENTITY;
    paths.push(virtual_path);
    Ok((paths, modes))
}

fn apply_primary_clone_with_virtual(
    saved_paths: &[DISPLAYCONFIG_PATH_INFO],
    saved_modes: &[DISPLAYCONFIG_MODE_INFO],
    virtual_source: &VirtualMirrorSource,
) -> Result<()> {
    let (paths, modes) = build_mirrored_config(saved_paths, saved_modes, virtual_source)?;
    let rc = unsafe {
        SetDisplayConfig(
            Some(&paths),
            Some(&modes),
            SDC_APPLY | SDC_USE_SUPPLIED_DISPLAY_CONFIG | SDC_ALLOW_CHANGES | SDC_VIRTUAL_MODE_AWARE,
        )
    };
    if rc != ERROR_SUCCESS.0 as i32 {
        bail!(
            "{} (SetDisplayConfig clone={rc})",
            tr("无法建立主屏与虚拟屏的复制显示", "Could not clone the primary display to the virtual display")
        );
    }
    Ok(())
}

fn apply_virtual_dpi(target_vd: &VirtualDisplayInfo, target_dpi: u16) -> bool {
    let Ok((paths, _)) = query_active_config() else {
        return false;
    };
    let Some(path) = paths.iter().find(|p| {
        same_luid(p.targetInfo.adapterId, target_vd.adapter_luid) && p.targetInfo.id == target_vd.target_id
    }) else {
        return false;
    };
    let before = vdisplay::query_monitor_dpi(path.sourceInfo.adapterId, path.sourceInfo.id).unwrap_or(0);
    let ok = vdisplay::set_monitor_dpi(path.sourceInfo.adapterId, path.sourceInfo.id, target_dpi);
    let after = vdisplay::query_monitor_dpi(path.sourceInfo.adapterId, path.sourceInfo.id).unwrap_or(0);
    log!(
        "privacy: virtual display {} DPI in exclusive topology: {}% -> {}% (want {}%, ok={ok})",
        target_vd.device_name,
        before,
        after,
        target_dpi
    );
    ok
}

/// Applies a CCD display topology containing ONLY virtual display path(s), with
/// `target_vd` positioned at `(0, 0)` as the primary desktop, WITHOUT saving to
/// Windows' persistent display database.
fn disable_physical_keep_virtual(
    target_vd: &VirtualDisplayInfo,
    all_vdisps: &[VirtualDisplayInfo],
) -> Result<()> {
    let (paths, mut modes) = query_active_config()?;
    let mut virt_paths: Vec<DISPLAYCONFIG_PATH_INFO> = paths
        .into_iter()
        .filter(|p| path_is_virtual(p, all_vdisps))
        .collect();
    if virt_paths.is_empty() {
        bail!(
            "{}",
            tr(
                "未找到已激活的虚拟屏输出，已取消开启隐私屏",
                "Could not locate the active virtual display output; cancelled privacy screen",
            )
        );
    }

    // Place the target virtual display at (0, 0) so Windows designates it as primary,
    // and shift any other active virtual displays cleanly to its right.
    let primary_idx = virt_paths
        .iter()
        .position(|p| {
            same_luid(p.targetInfo.adapterId, target_vd.adapter_luid) && p.targetInfo.id == target_vd.target_id
        })
        .unwrap_or(0);
    let mut next_x = 0i32;
    for (i, p) in virt_paths.iter_mut().enumerate() {
        p.flags |= DISPLAYCONFIG_PATH_ACTIVE;
        if let Some(sidx) = path_source_mode_idx(p)
            && sidx < modes.len()
            && modes[sidx].infoType == DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE
        {
            if i == primary_idx {
                modes[sidx].Anonymous.sourceMode.position = POINTL { x: 0, y: 0 };
                let w = unsafe { modes[sidx].Anonymous.sourceMode.width } as i32;
                next_x = next_x.max(w);
            }
        }
    }
    for (i, p) in virt_paths.iter().enumerate() {
        if i == primary_idx {
            continue;
        }
        if let Some(sidx) = path_source_mode_idx(p)
            && sidx < modes.len()
            && modes[sidx].infoType == DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE
        {
            modes[sidx].Anonymous.sourceMode.position = POINTL { x: next_x, y: 0 };
            let w = unsafe { modes[sidx].Anonymous.sourceMode.width } as i32;
            next_x += w;
        }
    }

    // IMPORTANT: omit SDC_SAVE_TO_DATABASE so a power loss or reboot restores physical monitors automatically.
    let rc = unsafe {
        SetDisplayConfig(
            Some(&virt_paths),
            Some(&modes),
            SDC_APPLY | SDC_USE_SUPPLIED_DISPLAY_CONFIG | SDC_ALLOW_CHANGES | SDC_VIRTUAL_MODE_AWARE,
        )
    };
    if rc != ERROR_SUCCESS.0 as i32 {
        bail!(
            "{} (SetDisplayConfig={rc})",
            tr("无法关闭物理显示器", "Failed to disable physical displays")
        );
    }
    Ok(())
}

/// Restores the physical display layout from `saved_paths`/`saved_modes`, falling
/// back to Windows' CCD database (`SDC_USE_DATABASE_CURRENT`) and then built-in
/// extend/internal topologies so the host can never remain dark.
/// Returns `true` if `SetDisplayConfig` succeeded.
fn restore_display_config(
    saved_paths: Option<&[DISPLAYCONFIG_PATH_INFO]>,
    saved_modes: Option<&[DISPLAYCONFIG_MODE_INFO]>,
) -> bool {
    unsafe {
        if let (Some(paths), Some(modes)) = (saved_paths, saved_modes)
            && !paths.is_empty()
        {
            let rc = SetDisplayConfig(
                Some(paths),
                Some(modes),
                SDC_APPLY | SDC_USE_SUPPLIED_DISPLAY_CONFIG | SDC_ALLOW_CHANGES,
            );
            if rc == ERROR_SUCCESS.0 as i32 {
                return true;
            }
            log!("privacy: exact SetDisplayConfig restore returned {rc}; trying SDC_USE_DATABASE_CURRENT");
        }
        let rc = SetDisplayConfig(None, None, SDC_APPLY | SDC_USE_DATABASE_CURRENT);
        if rc == ERROR_SUCCESS.0 as i32 {
            return true;
        }
        log!("privacy: SDC_USE_DATABASE_CURRENT returned {rc}; trying SDC_TOPOLOGY_EXTEND / INTERNAL");
        // Note: SDC_TOPOLOGY_* flags must NOT be combined with SDC_ALLOW_CHANGES (returns ERROR_INVALID_PARAMETER 87).
        let rc_ext = SetDisplayConfig(None, None, SDC_APPLY | SDC_TOPOLOGY_EXTEND);
        if rc_ext == ERROR_SUCCESS.0 as i32 {
            return true;
        }
        let rc_int = SetDisplayConfig(None, None, SDC_APPLY | SDC_TOPOLOGY_INTERNAL);
        if rc_int == ERROR_SUCCESS.0 as i32 {
            return true;
        }
        log!("privacy: fallback topology restore returned ext={rc_ext}, int={rc_int}");
        false
    }
}

/// Pure helper: whether `disable` should spawn the background unlock-restore
/// watcher after `SetDisplayConfig` failed on the Winlogon desktop.
/// A secure desktop can also be a UAC prompt. Only WTS can confirm the session lock.
fn session_locked(service: bool) -> bool {
    use windows::Win32::System::RemoteDesktop::{
        WTSFreeMemory, WTSGetActiveConsoleSessionId, WTSINFOEXW, WTSQuerySessionInformationW,
        WTSSessionInfoEx, WTS_CURRENT_SERVER_HANDLE, WTS_CURRENT_SESSION, WTS_SESSIONSTATE_LOCK,
    };
    let mut buf = windows::core::PWSTR::null();
    let mut len = 0;
    unsafe {
        let session_id = if service {
            let console = WTSGetActiveConsoleSessionId();
            if console != u32::MAX { console } else { WTS_CURRENT_SESSION }
        } else {
            WTS_CURRENT_SESSION
        };
        if WTSQuerySessionInformationW(Some(WTS_CURRENT_SERVER_HANDLE), session_id,
            WTSSessionInfoEx, &mut buf, &mut len).is_err() || buf.is_null() { return false; }
        let locked = len as usize >= size_of::<WTSINFOEXW>() && {
            let info = &*buf.0.cast::<WTSINFOEXW>();
            info.Level == 1 && info.Data.WTSInfoExLevel1.SessionFlags == WTS_SESSIONSTATE_LOCK as i32
        };
        WTSFreeMemory(buf.0.cast());
        locked
    }
}

fn wait_for_session_lock(service: bool, timeout: Duration) -> bool {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if session_locked(service) {
            return true;
        }
        thread::sleep(Duration::from_millis(100));
    }
    session_locked(service)
}

fn lock_workstation_and_wait(service: bool) -> bool {
    if session_locked(service) {
        return true;
    }
    if service {
        // In service mode (SYSTEM), spawning rundll32 in the interactive user's
        // session is far more reliable than impersonated LockWorkStation.
        match spawn_lock_as_user() {
            Ok(()) => {
                if wait_for_session_lock(true, Duration::from_millis(2500)) {
                    log!("privacy: workstation locked via user helper before restoring physical displays");
                    return true;
                }
            }
            Err(e) => {
                log!("privacy: spawn_lock_as_user failed: {e:#}; trying impersonated LockWorkStation");
            }
        }
        match crate::term_proc::as_user(true, || unsafe { LockWorkStation() }) {
            Ok(Ok(())) => {}
            Ok(Err(e)) => log!("privacy: impersonated LockWorkStation failed: {e}"),
            Err(e) => log!("privacy: as_user(LockWorkStation) failed: {e:#}"),
        }
        if wait_for_session_lock(true, Duration::from_millis(1500)) {
            log!("privacy: workstation locked via impersonation fallback");
            return true;
        }
        return false;
    }

    if let Err(e) = unsafe { LockWorkStation() } {
        log!("privacy: LockWorkStation failed: {e}; waiting briefly for desktop transition");
    }
    if wait_for_session_lock(false, Duration::from_millis(4000)) {
        log!("privacy: workstation locked before restoring physical displays");
        return true;
    }
    false
}

fn spawn_lock_as_user() -> Result<()> {
    use windows::Win32::{
        Foundation::CloseHandle,
        Security::{DuplicateTokenEx, SecurityIdentification, TOKEN_ALL_ACCESS, TokenPrimary},
        System::{
            RemoteDesktop::{WTSGetActiveConsoleSessionId, WTSQueryUserToken},
            Threading::{CREATE_NO_WINDOW, CreateProcessAsUserW, PROCESS_INFORMATION, STARTUPINFOW},
        },
    };
    use windows::core::{PCWSTR, PWSTR};
    unsafe {
        let session = WTSGetActiveConsoleSessionId();
        if session == u32::MAX {
            bail!("no active console session");
        }
        let mut user_tok = windows::Win32::Foundation::HANDLE::default();
        WTSQueryUserToken(session, &mut user_tok).map_err(|e| anyhow!("WTSQueryUserToken: {e}"))?;
        let mut primary = windows::Win32::Foundation::HANDLE::default();
        let dup = DuplicateTokenEx(user_tok, TOKEN_ALL_ACCESS, None, SecurityIdentification, TokenPrimary, &mut primary);
        let _ = CloseHandle(user_tok);
        dup.map_err(|e| anyhow!("DuplicateTokenEx: {e}"))?;

        let sysroot = std::env::var("SystemRoot").unwrap_or_else(|_| "C:\\Windows".into());
        let cmd_str = format!("\"{sysroot}\\System32\\rundll32.exe\" user32.dll,LockWorkStation\0");
        let mut cmd: Vec<u16> = cmd_str.encode_utf16().collect();
        let mut desktop: Vec<u16> = "winsta0\\default\0".encode_utf16().collect();
        let si = STARTUPINFOW {
            cb: size_of::<STARTUPINFOW>() as u32,
            lpDesktop: PWSTR(desktop.as_mut_ptr()),
            ..Default::default()
        };
        let mut pi = PROCESS_INFORMATION::default();
        let res = CreateProcessAsUserW(
            Some(primary),
            PCWSTR::null(),
            Some(PWSTR(cmd.as_mut_ptr())),
            None,
            None,
            false,
            CREATE_NO_WINDOW,
            None,
            PCWSTR::null(),
            &si,
            &mut pi,
        );
        let _ = CloseHandle(primary);
        res.map_err(|e| anyhow!("CreateProcessAsUserW(LockWorkStation): {e}"))?;
        let _ = CloseHandle(pi.hThread);
        let _ = CloseHandle(pi.hProcess);
        Ok(())
    }
}

/// Blocks physical local keyboard and mouse input on the host while allowing
/// all `SendInput`-injected remote control events through. `Ctrl+Alt+Del`
/// bypasses `WH_KEYBOARD_LL` at the Windows kernel level.
struct InputBlocker {
    tid: u32,
    join: Option<JoinHandle<()>>,
}

impl InputBlocker {
    fn start() -> Option<Self> {
        let (tx, rx) = std::sync::mpsc::channel::<u32>();
        let handle = thread::Builder::new()
            .name("privacy-input-block".into())
            .spawn(move || unsafe {
                let _ = crate::desktop::follow();
                let tid = GetCurrentThreadId();
                let inst = GetModuleHandleW(None).ok();
                let kb = SetWindowsHookExW(WH_KEYBOARD_LL, Some(kb_block_proc), inst.map(Into::into), 0).ok();
                let ms = SetWindowsHookExW(WH_MOUSE_LL, Some(mouse_block_proc), inst.map(Into::into), 0).ok();
                let _ = tx.send(tid);
                if kb.is_none() && ms.is_none() {
                    return;
                }
                let mut msg = MSG::default();
                while GetMessageW(&mut msg, None, 0, 0).as_bool() {
                    let _ = TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
                if let Some(h) = kb {
                    let _ = UnhookWindowsHookEx(h);
                }
                if let Some(h) = ms {
                    let _ = UnhookWindowsHookEx(h);
                }
            })
            .ok()?;
        let tid = rx.recv_timeout(Duration::from_secs(2)).ok()?;
        Some(Self { tid, join: Some(handle) })
    }
}

impl Drop for InputBlocker {
    fn drop(&mut self) {
        unsafe {
            let _ = PostThreadMessageW(self.tid, WM_QUIT, WPARAM(0), LPARAM(0));
        }
        if let Some(h) = self.join.take() {
            let _ = h.join();
        }
    }
}

unsafe extern "system" fn kb_block_proc(code: i32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    unsafe {
        if code >= 0 {
            let kb = &*(lparam.0 as *const KBDLLHOOKSTRUCT);
            if (kb.flags.0 & LLKHF_INJECTED.0) == 0 {
                return LRESULT(1);
            }
        }
        CallNextHookEx(Some(HHOOK::default()), code, wparam, lparam)
    }
}

unsafe extern "system" fn mouse_block_proc(code: i32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    unsafe {
        if code >= 0 {
            let ms = &*(lparam.0 as *const MSLLHOOKSTRUCT);
            if (ms.flags & LLMHF_INJECTED) == 0 {
                return LRESULT(1);
            }
        }
        CallNextHookEx(Some(HHOOK::default()), code, wparam, lparam)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use windows::core::GUID;

    #[test]
    fn choose_virtual_spec_clamps_physical_modes() {
        assert_eq!(choose_virtual_spec(2560, 1600, 120), (2560, 1600, 120));
        assert_eq!(choose_virtual_spec(1920, 1080, 60), (1920, 1080, 60));
        assert_eq!(choose_virtual_spec(0, 0, 60), (1920, 1080, 60));
        // Odd / ultra-high physical resolution clamped cleanly to SudoVDA bounds.
        assert_eq!(choose_virtual_spec(5120, 2880, 300), (3840, 2160, 240));
        // Portrait panel preserved cleanly.
        assert_eq!(choose_virtual_spec(1080, 1920, 60), (1080, 1920, 60));
        // Below minimum clamped cleanly.
        assert_eq!(choose_virtual_spec(800, 600, 30), (1280, 720, 60));
    }

    fn virtual_display_info(adapter_luid: LUID, target_id: u32) -> VirtualDisplayInfo {
        VirtualDisplayInfo {
            slot: 1,
            id: "virtual-1".into(),
            guid: GUID::default(),
            device_name: r"\\.\DISPLAY1".into(),
            adapter_luid,
            target_id,
            width: 1920,
            height: 1080,
            hz: 60,
            dpi_percent: 100,
            kind: DisplayKind::Session,
            source: DisplaySource::Remote {
                peer_id: "peer-a".into(),
                peer_name: "phone".into(),
            },
            peer_slot: 0,
            expires_at: None,
        }
    }

    #[test]
    fn physical_clone_path_is_not_misidentified_as_virtual_by_gdi_name() {
        let physical_luid = LUID { LowPart: 1, HighPart: 0 };
        let virtual_luid = LUID { LowPart: 2, HighPart: 0 };
        let virtual_display = virtual_display_info(virtual_luid, 7);

        let mut physical_path = DISPLAYCONFIG_PATH_INFO::default();
        physical_path.flags = DISPLAYCONFIG_PATH_ACTIVE;
        physical_path.targetInfo.adapterId = physical_luid;
        physical_path.targetInfo.id = 7;
        assert!(!path_is_virtual(&physical_path, &[virtual_display.clone()]));

        let mut virtual_path = DISPLAYCONFIG_PATH_INFO::default();
        virtual_path.flags = DISPLAYCONFIG_PATH_ACTIVE;
        virtual_path.targetInfo.adapterId = virtual_luid;
        virtual_path.targetInfo.id = 7;
        assert!(path_is_virtual(&virtual_path, &[virtual_display.clone()]));

        virtual_path.targetInfo.id = 8;
        assert!(!path_is_virtual(&virtual_path, &[virtual_display]));
    }

    #[test]
    fn mirrored_config_clones_primary_source_at_virtual_target_size() {
        let luid = LUID { LowPart: 1, HighPart: 0 };
        let mut physical_source = DISPLAYCONFIG_MODE_INFO::default();
        physical_source.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE;
        physical_source.id = 1;
        physical_source.adapterId = luid;
        physical_source.Anonymous.sourceMode.width = 2560;
        physical_source.Anonymous.sourceMode.height = 1600;
        let mut physical_target = DISPLAYCONFIG_MODE_INFO::default();
        physical_target.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_TARGET;
        physical_target.id = 1;
        physical_target.adapterId = luid;

        let mut physical_path = DISPLAYCONFIG_PATH_INFO::default();
        physical_path.flags = DISPLAYCONFIG_PATH_ACTIVE;
        physical_path.sourceInfo.adapterId = luid;
        physical_path.sourceInfo.Anonymous.modeInfoIdx = 0;
        physical_path.targetInfo.adapterId = luid;
        physical_path.targetInfo.Anonymous.modeInfoIdx = 1;

        let mut virtual_path = DISPLAYCONFIG_PATH_INFO::default();
        virtual_path.flags = DISPLAYCONFIG_PATH_ACTIVE;
        virtual_path.sourceInfo.adapterId = LUID { LowPart: 2, HighPart: 0 };
        virtual_path.targetInfo.adapterId = LUID { LowPart: 2, HighPart: 0 };
        virtual_path.targetInfo.id = 7;

        let mut virtual_target = DISPLAYCONFIG_MODE_INFO::default();
        virtual_target.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_TARGET;
        virtual_target.id = 7;
        virtual_target.adapterId = LUID { LowPart: 2, HighPart: 0 };
        virtual_target.Anonymous.targetMode.targetVideoSignalInfo.activeSize.cx = 1920;
        virtual_target.Anonymous.targetMode.targetVideoSignalInfo.activeSize.cy = 1080;
        let virtual_source = VirtualMirrorSource {
            path: virtual_path,
            target_mode: virtual_target,
            width: 1920,
            height: 1080,
        };

        let (paths, modes) = build_mirrored_config(
            &[physical_path],
            &[physical_source, physical_target],
            &virtual_source,
        )
        .unwrap();
        assert_eq!(paths.len(), 2);
        assert_eq!(modes.len(), 4);
        unsafe {
            assert_eq!(paths[1].sourceInfo.Anonymous.modeInfoIdx, 2);
            assert_eq!(paths[1].targetInfo.Anonymous.modeInfoIdx, 3);
        }
        unsafe {
            assert_eq!(modes[0].Anonymous.sourceMode.width, 1920);
            assert_eq!(modes[0].Anonymous.sourceMode.height, 1080);
            assert_eq!(modes[2].Anonymous.sourceMode.width, 1920);
            assert_eq!(modes[2].Anonymous.sourceMode.height, 1080);
            assert_eq!(modes[2].adapterId, LUID { LowPart: 2, HighPart: 0 });
        }
    }

    #[test]
    fn mirrored_config_dedupes_existing_virtual_path_and_uses_virtual_mode_bitfields() {
        let luid = LUID { LowPart: 1, HighPart: 0 };
        let vluid = LUID { LowPart: 2, HighPart: 0 };
        let mut physical_source = DISPLAYCONFIG_MODE_INFO::default();
        physical_source.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE;
        physical_source.id = 1;
        physical_source.adapterId = luid;
        physical_source.Anonymous.sourceMode.width = 2560;
        physical_source.Anonymous.sourceMode.height = 1600;
        let mut physical_target = DISPLAYCONFIG_MODE_INFO::default();
        physical_target.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_TARGET;
        physical_target.id = 1;
        physical_target.adapterId = luid;

        let mut physical_path = DISPLAYCONFIG_PATH_INFO::default();
        physical_path.flags = DISPLAYCONFIG_PATH_ACTIVE;
        physical_path.sourceInfo.adapterId = luid;
        physical_path.sourceInfo.Anonymous.modeInfoIdx = 0;
        physical_path.targetInfo.adapterId = luid;
        physical_path.targetInfo.Anonymous.modeInfoIdx = 1;

        let mut virtual_path = DISPLAYCONFIG_PATH_INFO::default();
        virtual_path.flags = DISPLAYCONFIG_PATH_ACTIVE | DISPLAYCONFIG_PATH_SUPPORT_VIRTUAL_MODE;
        virtual_path.sourceInfo.adapterId = vluid;
        virtual_path.sourceInfo.Anonymous.Anonymous._bitfield =
            DISPLAYCONFIG_PATH_CLONE_GROUP_INVALID;
        virtual_path.targetInfo.adapterId = vluid;
        virtual_path.targetInfo.id = 7;
        virtual_path.targetInfo.Anonymous.Anonymous._bitfield =
            DISPLAYCONFIG_PATH_DESKTOP_IMAGE_IDX_INVALID;

        let mut virtual_target = DISPLAYCONFIG_MODE_INFO::default();
        virtual_target.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_TARGET;
        virtual_target.id = 7;
        virtual_target.adapterId = vluid;
        virtual_target.Anonymous.targetMode.targetVideoSignalInfo.activeSize.cx = 1920;
        virtual_target.Anonymous.targetMode.targetVideoSignalInfo.activeSize.cy = 1080;
        let virtual_source = VirtualMirrorSource {
            path: virtual_path,
            target_mode: virtual_target,
            width: 1920,
            height: 1080,
        };

        let (paths, modes) = build_mirrored_config(
            &[physical_path, virtual_path],
            &[physical_source, physical_target],
            &virtual_source,
        )
        .unwrap();
        assert_eq!(paths.len(), 2);
        assert_eq!(
            paths
                .iter()
                .filter(|path| {
                    same_luid(path.targetInfo.adapterId, vluid) && path.targetInfo.id == 7
                })
                .count(),
            1
        );
        let clone = &paths[1];
        assert_eq!(source_mode_idx(clone), 2);
        assert_eq!(target_mode_idx(clone), 3);
        unsafe {
            assert_eq!(
                clone.sourceInfo.Anonymous.Anonymous._bitfield & 0xffff,
                DISPLAYCONFIG_PATH_CLONE_GROUP_INVALID
            );
            assert_eq!(
                clone.targetInfo.Anonymous.Anonymous._bitfield & 0xffff,
                DISPLAYCONFIG_PATH_DESKTOP_IMAGE_IDX_INVALID
            );
            assert_eq!(modes[3].Anonymous.targetMode.targetVideoSignalInfo.activeSize.cx, 1920);
            assert_eq!(modes[3].Anonymous.targetMode.targetVideoSignalInfo.activeSize.cy, 1080);
        }
    }

    #[test]
    fn mirrored_config_invalidates_physical_desktop_image_after_source_resize() {
        let luid = LUID { LowPart: 1, HighPart: 0 };
        let vluid = LUID { LowPart: 2, HighPart: 0 };
        let mut physical_source = DISPLAYCONFIG_MODE_INFO::default();
        physical_source.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE;
        physical_source.id = 1;
        physical_source.adapterId = luid;
        physical_source.Anonymous.sourceMode.width = 2560;
        physical_source.Anonymous.sourceMode.height = 1600;
        let mut physical_target = DISPLAYCONFIG_MODE_INFO::default();
        physical_target.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_TARGET;
        physical_target.id = 1;
        physical_target.adapterId = luid;

        let mut physical_path = DISPLAYCONFIG_PATH_INFO::default();
        physical_path.flags = DISPLAYCONFIG_PATH_ACTIVE | DISPLAYCONFIG_PATH_SUPPORT_VIRTUAL_MODE;
        physical_path.sourceInfo.adapterId = luid;
        physical_path.sourceInfo.Anonymous.Anonymous._bitfield =
            DISPLAYCONFIG_PATH_CLONE_GROUP_INVALID;
        physical_path.targetInfo.adapterId = luid;
        physical_path.targetInfo.Anonymous.Anonymous._bitfield = (1 << 16) | 9;

        let mut virtual_path = DISPLAYCONFIG_PATH_INFO::default();
        virtual_path.flags = DISPLAYCONFIG_PATH_ACTIVE | DISPLAYCONFIG_PATH_SUPPORT_VIRTUAL_MODE;
        virtual_path.sourceInfo.adapterId = vluid;
        virtual_path.targetInfo.adapterId = vluid;
        virtual_path.targetInfo.id = 7;

        let mut virtual_target = DISPLAYCONFIG_MODE_INFO::default();
        virtual_target.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_TARGET;
        virtual_target.id = 7;
        virtual_target.adapterId = vluid;
        virtual_target.Anonymous.targetMode.targetVideoSignalInfo.activeSize.cx = 1920;
        virtual_target.Anonymous.targetMode.targetVideoSignalInfo.activeSize.cy = 1080;
        let virtual_source = VirtualMirrorSource {
            path: virtual_path,
            target_mode: virtual_target,
            width: 1920,
            height: 1080,
        };

        let (paths, modes) = build_mirrored_config(
            &[physical_path],
            &[physical_source, physical_target],
            &virtual_source,
        )
        .unwrap();
        assert_eq!(source_mode_idx(&paths[0]), 0);
        assert_eq!(target_mode_idx(&paths[0]), 1);
        unsafe {
            assert_eq!(
                paths[0].targetInfo.Anonymous.Anonymous._bitfield & 0xffff,
                DISPLAYCONFIG_PATH_DESKTOP_IMAGE_IDX_INVALID
            );
            assert_eq!(modes[0].Anonymous.sourceMode.width, 1920);
            assert_eq!(modes[0].Anonymous.sourceMode.height, 1080);
        }
    }

    #[test]
    fn disabled_mirror_reports_no_privacy_but_keeps_the_virtual_session() {
        let controller = test_controller();
        let mut active = test_active("peer-a", 11);
        active.enabled = false;
        *controller.inner.state.lock().unwrap() = Some(active);

        assert!(!controller.is_active());
        assert!(controller.has_virtual_session());
        assert_eq!(controller.protected_display().as_deref(), Some("test-vdisplay"));
        assert!(!controller.on_peer_connected("peer-a", 12));
        assert_eq!(
            controller.inner.state.lock().unwrap().as_ref().unwrap().owner_session_id,
            12
        );
    }

    #[test]
    fn recovery_marker_structs_round_trip() {
        let mut p = DISPLAYCONFIG_PATH_INFO::default();
        p.flags = DISPLAYCONFIG_PATH_ACTIVE;
        p.sourceInfo.id = 3;
        p.targetInfo.id = 77;
        let mut m = DISPLAYCONFIG_MODE_INFO::default();
        m.infoType = DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE;
        m.id = 3;
        let marker = RecoveryMarker {
            version: 1,
            had_physical: true,
            created_vdisp_id: Some("uuid-1".into()),
            paths_hex: structs_to_hex(&[p]),
            modes_hex: structs_to_hex(&[m]),
            icon_snap: Some(vec![("Google Chrome.lnk".into(), 26, 180)]),
        };
        let json = serde_json::to_string(&marker).unwrap();
        let back: RecoveryMarker = serde_json::from_str(&json).unwrap();
        assert_eq!(back, marker);
        // Older recovery markers without `icon_snap` still deserialize cleanly.
        let legacy_json = format!(
            r#"{{"version":1,"had_physical":true,"created_vdisp_id":"uuid-1","paths_hex":"{}","modes_hex":"{}"}}"#,
            marker.paths_hex, marker.modes_hex
        );
        let legacy: RecoveryMarker = serde_json::from_str(&legacy_json).unwrap();
        assert_eq!(legacy.icon_snap, None);
        let paths: Vec<DISPLAYCONFIG_PATH_INFO> = structs_from_hex(&back.paths_hex).unwrap();
        let modes: Vec<DISPLAYCONFIG_MODE_INFO> = structs_from_hex(&back.modes_hex).unwrap();
        assert_eq!(paths.len(), 1);
        assert_eq!(paths[0].targetInfo.id, 77);
        assert_eq!(modes.len(), 1);
        assert_eq!(modes[0].id, 3);
    }

    #[test]
    fn grace_cancellation_matches_owner_only() {
        assert!(should_cancel_grace("peer-a", "peer-a"));
        assert!(!should_cancel_grace("peer-a", "peer-b"));
        assert!(!should_cancel_grace("", ""));
    }

    #[test]
    fn privacy_session_spec_keeps_controller_aspect_ratio() {
        let phone = VdisplaySpec {
            width: 2400,
            height: 1080,
            hz: 120,
            dpi_percent: 100,
        };
        assert_eq!(
            privacy_virtual_spec(Some(phone), (2560, 1440, 144, 150)),
            (2400, 1080, 120, 100, DisplayKind::Session)
        );

        let tablet = VdisplaySpec {
            width: 1600,
            height: 2560,
            hz: 90,
            dpi_percent: 100,
        };
        assert_eq!(
            privacy_virtual_spec(Some(tablet), (2560, 1440, 144, 150)),
            (1600, 2560, 90, 100, DisplayKind::Session)
        );

        let invalid = VdisplaySpec::default();
        assert_eq!(
            privacy_virtual_spec(Some(invalid), (1920, 1080, 60, 150)),
            (1920, 1080, 60, 150, DisplayKind::Temporary)
        );
    }

    fn test_controller() -> PrivacyController {
        PrivacyController::new(
            std::env::temp_dir().join("remote-control-plus-privacy-test.key"),
            false,
            None,
        )
    }

    fn test_active(peer_id: &str, session_id: u64) -> ActivePrivacy {
        ActivePrivacy {
            owner_peer_id: peer_id.to_string(),
            owner_session_id: session_id,
            enabled: true,
            had_physical: false,
            target_vdisp_id: "test-vdisplay".into(),
            created_vdisp_id: None,
            saved_paths: Vec::new(),
            saved_modes: Vec::new(),
            icon_snap: None,
            auto_guard_pause: None,
            input_blocker: None,
            lock_failed: false,
        }
    }

    #[test]
    fn old_session_cannot_disable_privacy_after_reconnect() {
        let controller = test_controller();
        *controller.inner.state.lock().unwrap() = Some(test_active("peer-a", 11));

        assert!(!controller.disable_for_session(22, false).unwrap());
        assert_eq!(controller.protected_display().as_deref(), Some("test-vdisplay"));
        assert_eq!(
            controller.inner.state.lock().unwrap().as_ref().unwrap().owner_session_id,
            11
        );
    }

    #[test]
    fn reconnect_adopts_existing_privacy_session() {
        let controller = test_controller();
        *controller.inner.state.lock().unwrap() = Some(test_active("peer-a", 11));

        assert!(controller.on_peer_connected("peer-a", 22));
        assert_eq!(
            controller.inner.state.lock().unwrap().as_ref().unwrap().owner_session_id,
            22
        );
        assert!(!controller.on_peer_connected("peer-b", 33));
    }

    #[test]
    fn stale_grace_generation_cannot_disable_privacy() {
        let controller = test_controller();
        *controller.inner.state.lock().unwrap() = Some(test_active("peer-a", 11));
        let stale_epoch = controller.inner.grace_gen.load(Ordering::SeqCst);
        controller.inner.grace_gen.fetch_add(1, Ordering::SeqCst);

        assert!(!controller.disable_after_grace(stale_epoch, 11, true).unwrap());
        assert!(controller.is_active());
    }

    #[test]
    fn stale_session_disconnect_does_not_start_grace_for_new_owner() {
        let controller = test_controller();
        *controller.inner.state.lock().unwrap() = Some(test_active("peer-a", 22));
        let before = controller.inner.grace_gen.load(Ordering::SeqCst);

        controller.on_peer_disconnected("peer-a", 11, Duration::ZERO, true);

        assert_eq!(controller.inner.grace_gen.load(Ordering::SeqCst), before);
        assert!(controller.is_active());
        assert_eq!(
            controller.inner.state.lock().unwrap().as_ref().unwrap().owner_session_id,
            22
        );
    }

    #[test]
    fn stale_session_enable_does_not_take_ownership_back() {
        let controller = test_controller();
        *controller.inner.state.lock().unwrap() = Some(test_active("peer-a", 22));

        let target = controller.enable("peer-a", "Phone", None, 11).unwrap();

        assert_eq!(target, "test-vdisplay");
        assert_eq!(
            controller.inner.state.lock().unwrap().as_ref().unwrap().owner_session_id,
            22
        );
    }
}
