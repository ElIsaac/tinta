// Physical display blanking with physical-keyboard wake failsafe (CONTRACT.md section 8).
// Linux (Hyprland): turns off physical outputs via DPMS while keeping the virtual `spenmouse`
// output alive, and watches real `/dev/input/event*` keyboards (excluding virtual/uinput devices)
// so pressing any key on the laptop immediately restores the screen.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

static BLANKED: AtomicBool = AtomicBool::new(false);
static ON_WAKE: Mutex<Option<Arc<dyn Fn() + Send + Sync>>> = Mutex::new(None);

pub fn set_on_wake(cb: Arc<dyn Fn() + Send + Sync>) {
    *ON_WAKE.lock().unwrap() = Some(cb);
}

pub fn is_blanked() -> bool {
    BLANKED.load(Ordering::Relaxed)
}

#[cfg(target_os = "linux")]
mod imp {
    use super::*;
    use crate::stream::{hyprctl, VIRT};
    use std::fs::{self, File};
    use std::io::Read;
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::OpenOptionsExt;
    use std::path::Path;

    static PHYSICAL_MONS: Mutex<Vec<String>> = Mutex::new(Vec::new());

    /// Extracts physical monitor names from `hyprctl monitors` output (excluding `spenmouse`).
    pub(super) fn parse_physical_monitors(monitors_txt: &str) -> Vec<String> {
        monitors_txt
            .lines()
            .filter_map(|l| l.strip_prefix("Monitor "))
            .filter_map(|r| r.split(' ').next())
            .filter(|&name| !name.is_empty() && name != VIRT)
            .map(str::to_string)
            .collect()
    }

    /// Checks whether a sysfs `capabilities/key` hex bitmap has standard keyboard letter keys
    /// (bits 16..=25 correspond to Q..P in Linux input-event-codes.h).
    pub(super) fn has_keyboard_keys(cap_key_hex: &str) -> bool {
        // sysfs prints space-separated u64/usize hex words, most-significant word first.
        let Some(low_word) = cap_key_hex.split_whitespace().last() else { return false };
        let Ok(bits) = u64::from_str_radix(low_word, 16) else { return false };
        const QWERTY_MASK: u64 = 0x03FF << 16; // KEY_Q (16) .. KEY_P (25)
        (bits & QWERTY_MASK) == QWERTY_MASK
    }

    fn has_ev_key(cap_ev_hex: &str) -> bool {
        let Some(low_word) = cap_ev_hex.split_whitespace().last() else { return false };
        u64::from_str_radix(low_word, 16).is_ok_and(|bits| (bits & 0b10) != 0)
    }

    fn open_physical_keyboards() -> Vec<File> {
        let mut files = Vec::new();
        let Ok(entries) = fs::read_dir("/sys/class/input") else { return files };
        for entry in entries.flatten() {
            let name = entry.file_name();
            let Some(ev_name) = name.to_str() else { continue };
            if !ev_name.starts_with("event") {
                continue;
            }
            let sys_dev = entry.path().join("device");
            // Exclude virtual/uinput devices (like spenmouse's own virtual keyboard).
            let Ok(canon) = fs::canonicalize(&sys_dev) else { continue };
            if canon.to_string_lossy().contains("/virtual/") {
                continue;
            }
            let ev_cap = fs::read_to_string(sys_dev.join("capabilities/ev")).unwrap_or_default();
            let key_cap = fs::read_to_string(sys_dev.join("capabilities/key")).unwrap_or_default();
            if !has_ev_key(&ev_cap) || !has_keyboard_keys(&key_cap) {
                continue;
            }
            let dev_path = Path::new("/dev/input").join(ev_name);
            if let Ok(f) = fs::OpenOptions::new()
                .read(true)
                .custom_flags(libc::O_NONBLOCK)
                .open(&dev_path)
            {
                files.push(f);
            }
        }
        files
    }

    fn dpms(on: bool, monitor: &str) {
        let state = if on { "on" } else { "off" };
        let ok = hyprctl(&["dispatch", "dpms", state, monitor])
            .is_ok_and(|out| out.trim() == "ok");
        if !ok {
            let b = if on { "true" } else { "false" };
            let _ = hyprctl(&[
                "eval",
                &format!("hl.dispatch(hl.dsp.dpms({{on={b}, monitor=\"{monitor}\"}}))"),
            ]);
        }
    }

    fn set_dpms_wake_on_input(enable: bool) {
        let b = if enable { "true" } else { "false" };
        let _ = hyprctl(&[
            "eval",
            &format!("hl.config({{[\"misc.mouse_move_enables_dpms\"]={b}, [\"misc.key_press_enables_dpms\"]={b}}})"),
        ]);
    }

    fn watch_physical_keyboards() {
        std::thread::spawn(move || {
            let mut files = open_physical_keyboards();
            if files.is_empty() {
                eprintln!("display: could not open physical keyboard /dev/input/event* (add user to 'input' group for physical-keyboard wake failsafe)");
                return;
            }
            let mut pollfds: Vec<libc::pollfd> = files
                .iter()
                .map(|f| libc::pollfd { fd: f.as_raw_fd(), events: libc::POLLIN, revents: 0 })
                .collect();
            // struct input_event on 64-bit Linux is 24 bytes: tv_sec(8), tv_usec(8), type(2), code(2), value(4).
            let ev_size = std::mem::size_of::<libc::timeval>() + 8;
            let mut buf = vec![0u8; ev_size * 16];

            while BLANKED.load(Ordering::Relaxed) {
                for p in &mut pollfds {
                    p.revents = 0;
                }
                // SAFETY: pollfds is a valid mutable slice of pollfd structs.
                let rc = unsafe { libc::poll(pollfds.as_mut_ptr(), pollfds.len() as libc::nfds_t, 250) };
                if rc <= 0 {
                    continue;
                }
                for (idx, p) in pollfds.iter().enumerate() {
                    if p.revents & libc::POLLIN == 0 {
                        continue;
                    }
                    let Ok(n) = files[idx].read(&mut buf) else { continue };
                    for chunk in buf[..n].chunks_exact(ev_size) {
                        let off = std::mem::size_of::<libc::timeval>();
                        let ev_type = u16::from_ne_bytes([chunk[off], chunk[off + 1]]);
                        let ev_value = i32::from_ne_bytes([
                            chunk[off + 4],
                            chunk[off + 5],
                            chunk[off + 6],
                            chunk[off + 7],
                        ]);
                        // EV_KEY (1) with value == 1 (key press) on a physical keyboard -> wake!
                        if ev_type == 1 && ev_value == 1 {
                            eprintln!("display: physical keyboard pressed, restoring laptop screen");
                            set_blank(false);
                            if let Some(cb) = ON_WAKE.lock().unwrap().as_ref().cloned() {
                                cb();
                            }
                            return;
                        }
                    }
                }
            }
        });
    }

    pub fn set_blank(on: bool) {
        if on {
            let Ok(out) = hyprctl(&["monitors"]) else { return };
            let mons = parse_physical_monitors(&out);
            if mons.is_empty() {
                return;
            }
            set_dpms_wake_on_input(false);
            for m in &mons {
                dpms(false, m);
            }
            *PHYSICAL_MONS.lock().unwrap() = mons;
            if !BLANKED.swap(true, Ordering::Relaxed) {
                watch_physical_keyboards();
            }
        } else {
            if !BLANKED.swap(false, Ordering::Relaxed) {
                return;
            }
            let mons: Vec<String> = PHYSICAL_MONS.lock().unwrap().drain(..).collect();
            set_dpms_wake_on_input(true);
            if mons.is_empty() {
                let _ = hyprctl(&["dispatch", "dpms", "on"]);
            } else {
                for m in &mons {
                    dpms(true, m);
                }
            }
        }
    }
}

#[cfg(target_os = "linux")]
pub fn set_blank(on: bool) {
    imp::set_blank(on);
}

#[cfg(not(target_os = "linux"))]
pub fn set_blank(_on: bool) {}

pub fn restore() {
    set_blank(false);
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::imp::{has_keyboard_keys, parse_physical_monitors};

    #[test]
    fn filters_out_virtual_monitor() {
        let txt = "Monitor eDP-1 (ID 0):\n\t1920x1200@60 at 0x0\n\nMonitor spenmouse (ID 2):\n\t2340x942@60 at 1920x0\n\nMonitor HDMI-A-1 (ID 1):\n";
        assert_eq!(parse_physical_monitors(txt), vec!["eDP-1", "HDMI-A-1"]);
    }

    #[test]
    fn detects_real_keyboard_capability_bitmap() {
        // Typical AT Translated Set 2 keyboard low word (has KEY_Q..KEY_P set)
        assert!(has_keyboard_keys("402000000 3803078f800d001 feffffdfffefffff fffffffffffffffe"));
        // Power button (only KEY_POWER)
        assert!(!has_keyboard_keys("10000000000000 0"));
        assert!(!has_keyboard_keys(""));
    }
}
