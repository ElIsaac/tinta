// Unified bidirectional notifications (CONTRACT.md section 8).
// Linux: watches org.freedesktop.Notifications via dbus-monitor and posts/closes via notify-send / gdbus.
// Non-Linux: stubs so the receiver builds cleanly everywhere.

use std::collections::HashMap;
#[cfg(target_os = "linux")]
use std::io::{BufRead, BufReader, Read};
#[cfg(target_os = "linux")]
use std::os::unix::ffi::OsStringExt;
#[cfg(target_os = "linux")]
use std::os::unix::process::CommandExt;
#[cfg(target_os = "linux")]
use std::path::{Path, PathBuf};
#[cfg(target_os = "linux")]
use std::process::{Command, Stdio};
use std::sync::Mutex;

const MAX_WIRE_BYTES: usize = 1200; // fits comfortably in one WSLIST UDP datagram (< 1500)
const MAX_MAP_ENTRIES: usize = 512;
#[cfg(any(target_os = "linux", test))]
const ICON_CHUNK: usize = 1000;
#[cfg(any(target_os = "linux", test))]
const ICON_MAX_CHUNKS: usize = 16;
#[cfg(target_os = "linux")]
const ICON_MAX_BYTES: usize = 12000;
#[cfg(target_os = "linux")]
const ICON_EXTS: [&str; 5] = ["svg", "png", "webp", "jpg", "jpeg"];

#[derive(Debug, PartialEq, Eq)]
pub enum Event {
    Posted { id: String, app: String, title: String, body: String },
    Closed { id: String },
}

#[derive(Default)]
struct IdMap {
    phone_to_linux: HashMap<String, u32>,
    linux_to_phone: HashMap<u32, String>,
}

impl IdMap {
    fn insert(&mut self, phone_id: String, linux_id: u32) {
        if self.phone_to_linux.len() >= MAX_MAP_ENTRIES {
            self.phone_to_linux.clear();
            self.linux_to_phone.clear();
        }
        if let Some(old_linux) = self.phone_to_linux.insert(phone_id.clone(), linux_id) {
            if old_linux != linux_id {
                self.linux_to_phone.remove(&old_linux);
            }
        }
        self.linux_to_phone.insert(linux_id, phone_id);
    }

    fn take_by_phone(&mut self, phone_id: &str) -> Option<u32> {
        let linux_id = self.phone_to_linux.remove(phone_id)?;
        self.linux_to_phone.remove(&linux_id);
        Some(linux_id)
    }

    fn take_by_linux(&mut self, linux_id: u32) -> Option<String> {
        let phone_id = self.linux_to_phone.remove(&linux_id)?;
        self.phone_to_linux.remove(&phone_id);
        Some(phone_id)
    }
}

static IDS: Mutex<Option<IdMap>> = Mutex::new(None);

fn with_ids<R>(f: impl FnOnce(&mut IdMap) -> R) -> R {
    let mut g = IDS.lock().unwrap();
    f(g.get_or_insert_with(IdMap::default))
}

fn clean_field(s: &str) -> String {
    s.replace(['\t', '\r', '\n'], " ").trim().to_string()
}

fn truncate_utf8(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = 0;
    for (i, c) in s.char_indices() {
        if i + c.len_utf8() > max_bytes {
            break;
        }
        end = i + c.len_utf8();
    }
    &s[..end]
}

/// Encodes an Event as a WSLIST payload ready to send to the phone.
pub fn encode_event(ev: &Event) -> String {
    match ev {
        Event::Posted { id, app, title, body } => {
            let id = clean_field(id);
            let app = clean_field(app);
            let title = clean_field(title);
            let body = body.replace('\r', "");
            let full = format!("notif\t{id}\t{app}\t{title}\t{body}");
            truncate_utf8(&full, MAX_WIRE_BYTES).to_string()
        }
        Event::Closed { id } => format!("notif_rm\t{}\n", clean_field(id)),
    }
}

/// Parses `<id>\t<app>\t<title>\t<body>` sent from the phone inside U+E02B..U+E02C.
pub fn parse_phone_payload(payload: &str) -> Option<(&str, &str, &str, &str)> {
    let mut parts = payload.splitn(4, '\t');
    let id = parts.next()?;
    let app = parts.next()?;
    let title = parts.next()?;
    let body = parts.next()?;
    if id.is_empty() || (title.is_empty() && body.is_empty()) {
        return None;
    }
    Some((id, app, title, body))
}

/// Displays (or updates) a notification received from the phone on this desktop.
#[cfg(target_os = "linux")]
pub fn show(payload: &str) {
    let Some((phone_id, app, title, body)) = parse_phone_payload(payload) else { return };
    let existing = with_ids(|m| m.phone_to_linux.get(phone_id).copied());
    let summary = if title.is_empty() {
        if app.is_empty() { "Teléfono" } else { app }
    } else {
        title
    };
    let app_name = if app.is_empty() { "Teléfono" } else { app };
    let mut cmd = Command::new("notify-send");
    cmd.args(["-p", "-a", app_name, "-h", "string:x-spenmouse:1"]);
    if let Some(rid) = existing {
        cmd.args(["-r", &rid.to_string()]);
    }
    cmd.arg("--").arg(summary);
    if !body.is_empty() {
        cmd.arg(body);
    }
    match cmd.stderr(Stdio::null()).output() {
        Ok(out) if out.status.success() => {
            if let Ok(linux_id) = String::from_utf8_lossy(&out.stdout).trim().parse::<u32>() {
                if linux_id != 0 {
                    with_ids(|m| m.insert(phone_id.to_string(), linux_id));
                }
            }
        }
        Ok(out) => eprintln!("notify-send: {}", out.status),
        Err(e) => eprintln!("notify-send: {e}"),
    }
}

#[cfg(not(target_os = "linux"))]
pub fn show(_payload: &str) {}

/// Closes a notification on this desktop when dismissed from the phone.
#[cfg(target_os = "linux")]
pub fn close(id: &str) {
    let linux_id = if let Some(rest) = id.strip_prefix("pc:") {
        rest.parse::<u32>().ok()
    } else {
        with_ids(|m| m.take_by_phone(id))
    };
    let Some(linux_id) = linux_id else { return };
    let _ = Command::new("gdbus")
        .args([
            "call",
            "--session",
            "--dest",
            "org.freedesktop.Notifications",
            "--object-path",
            "/org/freedesktop/Notifications",
            "--method",
            "org.freedesktop.Notifications.CloseNotification",
            &linux_id.to_string(),
        ])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
}

#[cfg(not(target_os = "linux"))]
pub fn close(_id: &str) {}

#[cfg(any(target_os = "linux", test))]
#[derive(Debug, Default, PartialEq, Eq)]
struct IconHints {
    app_icon: String,
    image_path: String,
    desktop_entry: String,
}

#[cfg(any(target_os = "linux", test))]
#[derive(Debug, PartialEq, Eq)]
enum DbusMsg {
    Notify {
        serial: u64,
        app: String,
        replaces_id: u32,
        summary: String,
        body: String,
        icon: IconHints,
        from_spenmouse: bool,
    },
    Return {
        reply_serial: u64,
        id: u32,
    },
    Closed {
        id: u32,
    },
}

#[cfg(any(target_os = "linux", test))]
fn header_u64(header: &str, key: &str) -> Option<u64> {
    let pat = format!("{key}=");
    let rest = header.split(&pat).nth(1)?;
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

#[cfg(any(target_os = "linux", test))]
fn is_top_level_arg(line: &str) -> bool {
    ["   string \"", "   array [", "   uint32 ", "   int32 "].iter().any(|p| line.starts_with(p))
}

/// Value of a `variant string "..."` line inside a hints dict entry.
#[cfg(any(target_os = "linux", test))]
fn hint_string(line: &str) -> Option<&str> {
    line.trim_start().strip_prefix("variant")?.trim_start().strip_prefix("string \"")?.strip_suffix('"')
}

#[cfg(any(target_os = "linux", test))]
fn parse_dbus_message(lines: &[String]) -> Option<DbusMsg> {
    let header = lines.first()?;
    if header.starts_with("method call ") && header.contains("member=Notify") {
        let serial = header_u64(header, "serial").unwrap_or(0);
        // Notify args: string app, uint32 replaces_id, string icon, string summary, string body, array actions, array hints, int32 timeout
        let mut strings: Vec<String> = Vec::new();
        let mut replaces_id: u32 = 0;
        let mut got_replaces = false;
        let mut from_spenmouse = false;
        let mut icon = IconHints::default();
        let mut i = 1;
        while i < lines.len() {
            let line = &lines[i];
            if strings.len() == 4 && line.contains("string \"x-spenmouse\"") {
                from_spenmouse = true;
            }
            if strings.len() == 4 {
                let key = line.strip_prefix("         string \"").and_then(|r| r.strip_suffix('"'));
                if let (Some(key), Some(val)) = (key, lines.get(i + 1).and_then(|l| hint_string(l))) {
                    match key {
                        "desktop-entry" => icon.desktop_entry = val.to_string(),
                        "image-path" | "image_path" => icon.image_path = val.to_string(),
                        _ => {}
                    }
                }
            }
            if !got_replaces && strings.len() == 1 {
                if let Some(rest) = line.strip_prefix("   uint32 ") {
                    replaces_id = rest.trim().parse().unwrap_or(0);
                    got_replaces = true;
                    i += 1;
                    continue;
                }
            }
            if strings.len() < 4 {
                if let Some(rest) = line.strip_prefix("   string \"") {
                    // dbus-monitor does not escape quotes, so a multi-line string only ends at a '"'
                    // followed by the next argument; otherwise body text could pose as hints.
                    let mut val = rest.to_string();
                    loop {
                        if val.ends_with('"') && lines.get(i + 1).map_or(true, |l| is_top_level_arg(l)) {
                            val.pop();
                            break;
                        }
                        if i + 1 >= lines.len() {
                            break;
                        }
                        i += 1;
                        val.push('\n');
                        val.push_str(&lines[i]);
                    }
                    strings.push(val);
                    i += 1;
                    continue;
                }
            }
            i += 1;
        }
        if strings.len() < 4 {
            return None;
        }
        let body = strings.pop().unwrap();
        let summary = strings.pop().unwrap();
        icon.app_icon = strings.pop().unwrap();
        let app = strings.pop().unwrap();
        return Some(DbusMsg::Notify { serial, app, replaces_id, summary, body, icon, from_spenmouse });
    }
    if header.starts_with("method return ") {
        let reply_serial = header_u64(header, "reply_serial")?;
        for line in &lines[1..] {
            if let Some(rest) = line.strip_prefix("   uint32 ") {
                if let Ok(id) = rest.trim().parse::<u32>() {
                    return Some(DbusMsg::Return { reply_serial, id });
                }
            }
        }
        return None;
    }
    if header.starts_with("signal ") && header.contains("member=NotificationClosed") {
        for line in &lines[1..] {
            if let Some(rest) = line.strip_prefix("   uint32 ") {
                if let Ok(id) = rest.trim().parse::<u32>() {
                    return Some(DbusMsg::Closed { id });
                }
            }
        }
        return None;
    }
    None
}

/// Icon names and desktop ids are joined into paths, so they must stay inside their directory.
#[cfg(any(target_os = "linux", test))]
fn safe_name(s: &str) -> bool {
    !s.is_empty() && !s.contains('/') && !s.contains("..")
}

#[cfg(any(target_os = "linux", test))]
fn base64(data: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut s = String::with_capacity((data.len() + 2) / 3 * 4);
    for c in data.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        for k in 0..4 {
            s.push(if k <= c.len() { T[((n >> (18 - 6 * k)) & 63) as usize] as char } else { '=' });
        }
    }
    s
}

/// Splits a base64 icon into the `icon` WSLIST lines sent right before its `notif`.
#[cfg(any(target_os = "linux", test))]
fn icon_chunks(id: &str, b64: &str) -> Vec<String> {
    let id = clean_field(id);
    let parts: Vec<&[u8]> = b64.as_bytes().chunks(ICON_CHUNK).collect();
    if parts.is_empty() || parts.len() > ICON_MAX_CHUNKS {
        return Vec::new();
    }
    let n = parts.len();
    parts
        .iter()
        .enumerate()
        .map(|(k, c)| format!("icon\t{id}\t{}\t{n}\t{}", k + 1, String::from_utf8_lossy(c)))
        .collect()
}

#[cfg(target_os = "linux")]
fn home_dir() -> Option<PathBuf> {
    std::env::var_os("HOME").filter(|h| !h.is_empty()).map(PathBuf::from)
}

#[cfg(target_os = "linux")]
fn data_dirs() -> Vec<PathBuf> {
    let home = home_dir();
    let env_dirs = |key: &str| -> Vec<PathBuf> {
        std::env::var_os(key)
            .map(|v| std::env::split_paths(&v).filter(|p| p.is_absolute()).collect())
            .unwrap_or_default()
    };
    let mut dirs = env_dirs("XDG_DATA_HOME");
    if dirs.is_empty() {
        dirs.extend(home.as_ref().map(|h| h.join(".local/share")));
    }
    let system = env_dirs("XDG_DATA_DIRS");
    if system.is_empty() {
        dirs.extend([PathBuf::from("/usr/local/share"), PathBuf::from("/usr/share")]);
    } else {
        dirs.extend(system);
    }
    dirs.extend(home.map(|h| h.join(".local/share/flatpak/exports/share")));
    dirs.push(PathBuf::from("/var/lib/flatpak/exports/share"));
    dirs
}

/// `Icon=` of the first `applications/<id>.desktop` found, from its [Desktop Entry] group.
#[cfg(target_os = "linux")]
fn desktop_icon(id: &str, dirs: &[PathBuf]) -> Option<String> {
    if !safe_name(id) {
        return None;
    }
    let text = dirs.iter().find_map(|d| std::fs::read_to_string(d.join(format!("applications/{id}.desktop"))).ok())?;
    let mut in_entry = false;
    for line in text.lines().map(str::trim) {
        if line.starts_with('[') {
            in_entry = line == "[Desktop Entry]";
        } else if let Some(v) = line.strip_prefix("Icon").and_then(|r| r.trim_start().strip_prefix('=')) {
            if in_entry {
                let v = v.trim();
                return (!v.is_empty()).then(|| v.to_string());
            }
        }
    }
    None
}

#[cfg(target_os = "linux")]
fn icon_candidates(app: &str, hints: &IconHints, dirs: &[PathBuf]) -> Vec<String> {
    let mut c = vec![hints.app_icon.clone(), hints.image_path.clone()];
    // Some apps send the file name, but an id may itself end in ".desktop" (com.jgraph.drawio.desktop).
    for entry in [Some(hints.desktop_entry.as_str()), hints.desktop_entry.strip_suffix(".desktop")].into_iter().flatten() {
        c.extend(desktop_icon(entry, dirs));
        c.push(entry.to_string());
    }
    c.extend(desktop_icon(app, dirs));
    c.push(app.to_lowercase());
    c.retain(|s| !s.is_empty());
    c
}

#[cfg(target_os = "linux")]
fn percent_decode(s: &str) -> Option<Vec<u8>> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            let hex = b.get(i + 1..i + 3)?;
            out.push(u8::from_str_radix(std::str::from_utf8(hex).ok()?, 16).ok()?);
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    Some(out)
}

/// Path named by a candidate given as a file:// URI or an absolute path; None for icon names.
#[cfg(target_os = "linux")]
fn candidate_path(c: &str) -> Option<PathBuf> {
    if let Some(rest) = c.strip_prefix("file://") {
        let rest = rest.strip_prefix("localhost").unwrap_or(rest);
        if !rest.starts_with('/') {
            return None;
        }
        return Some(PathBuf::from(std::ffi::OsString::from_vec(percent_decode(rest)?)));
    }
    c.starts_with('/').then(|| PathBuf::from(c))
}

#[cfg(target_os = "linux")]
fn icon_ext(p: &Path) -> Option<&'static str> {
    let ext = p.extension()?.to_str()?.to_ascii_lowercase();
    ICON_EXTS.into_iter().find(|e| *e == ext)
}

#[cfg(target_os = "linux")]
fn is_file(p: &Path) -> bool {
    std::fs::metadata(p).is_ok_and(|m| m.is_file())
}

#[cfg(target_os = "linux")]
fn png_width(p: &Path) -> u32 {
    let mut b = [0u8; 24];
    match std::fs::File::open(p).and_then(|mut f| f.read_exact(&mut b)) {
        Ok(()) if &b[12..16] == b"IHDR" => u32::from_be_bytes([b[16], b[17], b[18], b[19]]),
        _ => 0,
    }
}

// Scores: svg is best, a png scores its width + 1, other formats 0; a score > 96 is good enough to stop.
#[cfg(target_os = "linux")]
fn consider_icon(dir: &Path, name: &str, best: &mut Option<(u32, PathBuf)>) {
    for ext in ICON_EXTS {
        let p = dir.join(format!("{name}.{ext}"));
        if !is_file(&p) {
            continue;
        }
        let score = match ext {
            "svg" => u32::MAX,
            "png" => png_width(&p).saturating_add(1),
            _ => 0,
        };
        if best.as_ref().map_or(true, |(s, _)| score > *s) {
            *best = Some((score, p));
        }
    }
}

#[cfg(target_os = "linux")]
fn good_icon(best: &Option<(u32, PathBuf)>) -> bool {
    best.as_ref().is_some_and(|(s, _)| *s > 96)
}

/// Both `<size>/apps/` (hicolor) and `apps/<size>/` (Flat-Remix, breeze) layouts.
#[cfg(target_os = "linux")]
fn find_in_theme(theme_dir: &Path, name: &str, best: &mut Option<(u32, PathBuf)>) {
    let Ok(level1) = std::fs::read_dir(theme_dir) else { return };
    for d1 in level1.flatten() {
        let n1 = d1.file_name();
        if n1.to_string_lossy().contains("symbolic") {
            continue;
        }
        let Ok(level2) = std::fs::read_dir(d1.path()) else { continue };
        for d2 in level2.flatten() {
            let n2 = d2.file_name();
            if n2.to_string_lossy().contains("symbolic") || (n1 != "apps" && n2 != "apps") {
                continue;
            }
            consider_icon(&d2.path(), name, best);
            if good_icon(best) {
                return;
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn current_icon_theme() -> Option<String> {
    let out = Command::new("gsettings")
        .args(["get", "org.gnome.desktop.interface", "icon-theme"])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    let s = String::from_utf8_lossy(&out.stdout);
    let theme = s.trim().trim_matches('\'');
    (out.status.success() && safe_name(theme)).then(|| theme.to_string())
}

#[cfg(target_os = "linux")]
fn find_icon(name: &str, dirs: &[PathBuf]) -> Option<PathBuf> {
    if !safe_name(name) || name.ends_with("-symbolic") {
        return None;
    }
    let mut roots: Vec<PathBuf> = home_dir().map(|h| h.join(".icons")).into_iter().collect();
    roots.extend(dirs.iter().map(|d| d.join("icons")));
    let mut themes: Vec<String> = current_icon_theme().filter(|t| t != "hicolor").into_iter().collect();
    themes.push("hicolor".into());
    for theme in &themes {
        let mut best = None;
        for root in &roots {
            find_in_theme(&root.join(theme), name, &mut best);
            if good_icon(&best) {
                break;
            }
        }
        if let Some((_, p)) = best {
            return Some(p);
        }
    }
    let mut best = None;
    for d in dirs {
        consider_icon(&d.join("pixmaps"), name, &mut best);
        if good_icon(&best) {
            break;
        }
    }
    best.map(|(_, p)| p)
}

#[cfg(target_os = "linux")]
fn resolve_icon(candidates: &[String], dirs: &[PathBuf]) -> Option<PathBuf> {
    candidates.iter().find_map(|c| match candidate_path(c) {
        Some(p) => (is_file(&p) && icon_ext(&p).is_some()).then_some(p),
        None => find_icon(c, dirs),
    })
}

#[cfg(target_os = "linux")]
fn icon_webp(path: &Path) -> Option<Vec<u8>> {
    // The explicit coder prefix keeps a crafted file name from selecting another ImageMagick coder.
    let mut input = std::ffi::OsString::from(format!("{}:", icon_ext(path)?));
    input.push(path.as_os_str());
    input.push("[0]");
    let out = Command::new("timeout")
        .args(["3", "magick", "-background", "none"])
        .arg(input)
        .args(["-resize", "96x96", "-strip", "-quality", "80", "webp:-"])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    (out.status.success() && !out.stdout.is_empty() && out.stdout.len() <= ICON_MAX_BYTES).then_some(out.stdout)
}

/// `icon` lines for a notification, resolved and converted at most once per distinct source.
#[cfg(target_os = "linux")]
fn icon_packets(cache: &mut HashMap<String, Option<String>>, id: &str, app: &str, hints: &IconHints) -> Vec<String> {
    let dirs = data_dirs();
    let candidates = icon_candidates(app, hints, &dirs);
    // A path may be a temp file rewritten with a new image, so its mtime and size are part of the key.
    let mut key = String::new();
    for c in &candidates {
        key.push_str(c);
        if let Some(m) = candidate_path(c).and_then(|p| std::fs::metadata(p).ok()) {
            key.push_str(&format!("\0{:?}\0{}", m.modified().ok(), m.len()));
        }
        key.push('\0');
    }
    let b64 = match cache.get(&key) {
        Some(v) => v.clone(),
        None => {
            let v = resolve_icon(&candidates, &dirs).and_then(|p| icon_webp(&p)).map(|d| base64(&d));
            if cache.len() > 64 {
                cache.clear();
            }
            cache.insert(key, v.clone());
            v
        }
    };
    b64.map(|b| icon_chunks(id, &b)).unwrap_or_default()
}

#[cfg(target_os = "linux")]
fn notif_daemon_owner() -> Option<String> {
    let out = Command::new("gdbus")
        .args([
            "call",
            "--session",
            "--dest",
            "org.freedesktop.DBus",
            "--object-path",
            "/org/freedesktop/DBus",
            "--method",
            "org.freedesktop.DBus.GetNameOwner",
            "org.freedesktop.Notifications",
        ])
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    // Output looks like: "(':1.42',)\n"
    let s = String::from_utf8_lossy(&out.stdout);
    let start = s.find('\'')? + 1;
    let end = s[start..].find('\'')? + start;
    let owner = s[start..end].trim();
    (!owner.is_empty()).then(|| owner.to_string())
}

/// Returns and close signals are complete at their id; waiting for the next header would hold back the last notification.
#[cfg(any(target_os = "linux", test))]
fn is_complete(block: &[String]) -> bool {
    matches!(block, [header, .., last] if !header.starts_with("method call ") && is_msg_header(header) && last.starts_with("   uint32 "))
}

#[cfg(any(target_os = "linux", test))]
fn is_msg_header(line: &str) -> bool {
    line.starts_with("method call ")
        || line.starts_with("method return ")
        || line.starts_with("signal ")
        || line.starts_with("error ")
}

/// `on_event` gets each event plus a function that returns its `icon` lines (empty for Closed);
/// call it only when the event is really sent, since it may run ImageMagick.
#[cfg(target_os = "linux")]
pub fn watch(on_event: impl Fn(Event, &mut dyn FnMut() -> Vec<String>) + Send + 'static) {
    std::thread::spawn(move || {
        let owner = notif_daemon_owner();
        let mut args = vec![
            "--session".to_string(),
            "type='method_call',interface='org.freedesktop.Notifications',member='Notify'".to_string(),
            "type='signal',interface='org.freedesktop.Notifications',member='NotificationClosed'".to_string(),
        ];
        if let Some(ref o) = owner {
            args.push(format!("type='method_return',sender='{o}'"));
        }
        let mut cmd = Command::new("dbus-monitor");
        cmd.args(&args).stdout(Stdio::piped()).stderr(Stdio::null());
        // SAFETY: prctl(PR_SET_PDEATHSIG) is async-signal-safe.
        unsafe {
            cmd.pre_exec(|| {
                libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL);
                Ok(())
            });
        }
        let child = cmd.spawn();
        let Ok(mut child) = child else {
            eprintln!("notifications: dbus-monitor is not available, desktop notifications will not be synced");
            return;
        };

        let track_returns = owner.is_some();
        let mut pending: HashMap<u64, (String, String, String, IconHints)> = HashMap::new();
        let mut icons: HashMap<String, Option<String>> = HashMap::new();
        let mut fallback_seq: u64 = 0;
        let mut block: Vec<String> = Vec::new();

        let mut flush = |lines: &mut Vec<String>| {
            if lines.is_empty() {
                return;
            }
            if let Some(msg) = parse_dbus_message(lines) {
                match msg {
                    DbusMsg::Notify { serial, app, replaces_id, summary, body, icon, from_spenmouse } => {
                        if !from_spenmouse && (!summary.is_empty() || !body.is_empty()) {
                            if track_returns && serial != 0 {
                                if pending.len() > 64 {
                                    pending.clear();
                                }
                                pending.insert(serial, (app, summary, body, icon));
                            } else {
                                let id = if replaces_id != 0 {
                                    format!("pc:{replaces_id}")
                                } else {
                                    fallback_seq += 1;
                                    format!("pc:n{fallback_seq}")
                                };
                                let ev = Event::Posted { id: id.clone(), app: app.clone(), title: summary, body };
                                on_event(ev, &mut || icon_packets(&mut icons, &id, &app, &icon));
                            }
                        }
                    }
                    DbusMsg::Return { reply_serial, id } => {
                        if let Some((app, title, body, icon)) = pending.remove(&reply_serial) {
                            let id = format!("pc:{id}");
                            let ev = Event::Posted { id: id.clone(), app: app.clone(), title, body };
                            on_event(ev, &mut || icon_packets(&mut icons, &id, &app, &icon));
                        }
                    }
                    DbusMsg::Closed { id } => {
                        let wire_id = with_ids(|m| m.take_by_linux(id))
                            .unwrap_or_else(|| format!("pc:{id}"));
                        on_event(Event::Closed { id: wire_id }, &mut || Vec::new());
                    }
                }
            }
            lines.clear();
        };

        let reader = BufReader::new(child.stdout.take().unwrap());
        for line in reader.lines().map_while(Result::ok) {
            if is_msg_header(&line) {
                flush(&mut block);
            }
            block.push(line);
            if is_complete(&block) {
                flush(&mut block);
            }
        }
        flush(&mut block);
    });
}

#[cfg(not(target_os = "linux"))]
pub fn watch(_on_event: impl Fn(Event, &mut dyn FnMut() -> Vec<String>) + Send + 'static) {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_notify_multiline_and_spenmouse_hint() {
        let sample = [
            "method call time=1700000000.123 sender=:1.99 -> destination=org.freedesktop.Notifications serial=42 path=/org/freedesktop/Notifications; interface=org.freedesktop.Notifications; member=Notify",
            "   string \"Slack\"",
            "   uint32 7",
            "   string \"slack\"",
            "   string \"Nuevo mensaje\"",
            "   string \"Linea 1",
            "Linea 2\"",
            "   array [",
            "   ]",
            "   array [",
            "      dict entry(",
            "         string \"urgency\"",
            "         variant             byte 1",
            "      )",
            "   ]",
            "   int32 -1",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect::<Vec<_>>();
        assert_eq!(
            parse_dbus_message(&sample),
            Some(DbusMsg::Notify {
                serial: 42,
                app: "Slack".into(),
                replaces_id: 7,
                summary: "Nuevo mensaje".into(),
                body: "Linea 1\nLinea 2".into(),
                icon: IconHints { app_icon: "slack".into(), ..Default::default() },
                from_spenmouse: false,
            })
        );

        let own = [
            "method call time=1.0 sender=:1.99 -> destination=org.freedesktop.Notifications serial=43 path=/org/freedesktop/Notifications; interface=org.freedesktop.Notifications; member=Notify",
            "   string \"WhatsApp\"",
            "   uint32 0",
            "   string \"\"",
            "   string \"Ana\"",
            "   string \"Hola\"",
            "   array [",
            "   ]",
            "   array [",
            "      dict entry(",
            "         string \"x-spenmouse\"",
            "         variant             string \"1\"",
            "      )",
            "   ]",
            "   int32 -1",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect::<Vec<_>>();
        assert_eq!(
            parse_dbus_message(&own),
            Some(DbusMsg::Notify {
                serial: 43,
                app: "WhatsApp".into(),
                replaces_id: 0,
                summary: "Ana".into(),
                body: "Hola".into(),
                icon: IconHints::default(),
                from_spenmouse: true,
            })
        );
    }

    #[test]
    fn parses_icon_hints_but_not_from_body() {
        let sample = [
            "method call time=1.0 sender=:1.99 -> destination=org.freedesktop.Notifications serial=44 path=/org/freedesktop/Notifications; interface=org.freedesktop.Notifications; member=Notify",
            "   string \"kitty\"",
            "   uint32 0",
            "   string \"file:///tmp/a%20b.png\"",
            "   string \"Done\"",
            "   string \"Mira:",
            "      dict entry(",
            "         string \"desktop-entry\"",
            "         variant             string \"evil\"",
            "      )\"",
            "   array [",
            "      string \"desktop-entry\"",
            "      string \"Open\"",
            "   ]",
            "   array [",
            "      dict entry(",
            "         string \"image-data\"",
            "         variant             struct {",
            "               int32 1",
            "            }",
            "      )",
            "      dict entry(",
            "         string \"desktop-entry\"",
            "         variant             string \"kitty\"",
            "      )",
            "      dict entry(",
            "         string \"image_path\"",
            "         variant             string \"/tmp/i.png\"",
            "      )",
            "   ]",
            "   int32 -1",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect::<Vec<_>>();
        assert_eq!(
            parse_dbus_message(&sample),
            Some(DbusMsg::Notify {
                serial: 44,
                app: "kitty".into(),
                replaces_id: 0,
                summary: "Done".into(),
                body: "Mira:\n      dict entry(\n         string \"desktop-entry\"\n         variant             string \"evil\"\n      )".into(),
                icon: IconHints {
                    app_icon: "file:///tmp/a%20b.png".into(),
                    image_path: "/tmp/i.png".into(),
                    desktop_entry: "kitty".into(),
                },
                from_spenmouse: false,
            })
        );
    }

    #[test]
    fn base64_vectors() {
        assert_eq!(base64(b""), "");
        assert_eq!(base64(b"f"), "Zg==");
        assert_eq!(base64(b"fo"), "Zm8=");
        assert_eq!(base64(b"foo"), "Zm9v");
        assert_eq!(base64(&[0xfb, 0xff]), "+/8=");
    }

    #[test]
    fn chunks_icon() {
        let b64 = "A".repeat(2500);
        let parts = icon_chunks("pc:\t1", &b64);
        assert_eq!(parts.len(), 3);
        assert_eq!(parts[0], format!("icon\tpc: 1\t1\t3\t{}", "A".repeat(1000)));
        assert_eq!(parts[1], format!("icon\tpc: 1\t2\t3\t{}", "A".repeat(1000)));
        assert_eq!(parts[2], format!("icon\tpc: 1\t3\t3\t{}", "A".repeat(500)));
        assert_eq!(icon_chunks("pc:1", &"A".repeat(16 * ICON_CHUNK)).len(), ICON_MAX_CHUNKS);
        assert!(icon_chunks("pc:1", &"A".repeat(16 * ICON_CHUNK + 1)).is_empty());
        assert!(icon_chunks("pc:1", "").is_empty());
    }

    #[test]
    fn rejects_unsafe_names() {
        assert!(safe_name("kitty"));
        assert!(safe_name("org.gnome.Nautilus"));
        assert!(!safe_name(""));
        assert!(!safe_name("../kitty"));
        assert!(!safe_name("a..b"));
        assert!(!safe_name("apps/kitty"));
        assert!(!safe_name("/usr/share/icons/kitty"));
    }

    #[test]
    fn parses_return_and_closed() {
        let ret = [
            "method return time=1.0 sender=:1.12 -> destination=:1.99 serial=10 reply_serial=42",
            "   uint32 108",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect::<Vec<_>>();
        assert_eq!(parse_dbus_message(&ret), Some(DbusMsg::Return { reply_serial: 42, id: 108 }));

        let closed = [
            "signal time=1.0 sender=:1.12 -> destination=(null destination) serial=11 path=/org/freedesktop/Notifications; interface=org.freedesktop.Notifications; member=NotificationClosed",
            "   uint32 108",
            "   uint32 2",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect::<Vec<_>>();
        assert_eq!(parse_dbus_message(&closed), Some(DbusMsg::Closed { id: 108 }));
    }

    #[test]
    fn encodes_and_truncates_utf8() {
        let ev = Event::Posted {
            id: "pc:12".into(),
            app: "App\tX".into(),
            title: "Tit\nulo".into(),
            body: "ñ".repeat(700),
        };
        let wire = encode_event(&ev);
        assert!(wire.len() <= MAX_WIRE_BYTES);
        assert!(wire.starts_with("notif\tpc:12\tApp X\tTit ulo\t"));
        assert_eq!(encode_event(&Event::Closed { id: "pc:12".into() }), "notif_rm\tpc:12\n");
    }

    #[test]
    fn parses_phone_payload() {
        assert_eq!(
            parse_phone_payload("0|com.wa|1|null|100\tWhatsApp\tAna\tHola\nmundo"),
            Some(("0|com.wa|1|null|100", "WhatsApp", "Ana", "Hola\nmundo"))
        );
        assert_eq!(parse_phone_payload("\tApp\tTitle\tBody"), None);
        assert_eq!(parse_phone_payload("id\tApp\t\t"), None);
    }

    #[test]
    fn returns_and_closes_complete_at_their_id() {
        let done = |lines: &[&str]| is_complete(&lines.iter().map(|s| s.to_string()).collect::<Vec<_>>());
        assert!(done(&["method return time=1.0 reply_serial=42", "   uint32 104"]));
        assert!(done(&["signal time=1.0 member=NotificationClosed", "   uint32 104"]));
        assert!(!done(&["method return time=1.0 reply_serial=42"]));
        assert!(!done(&["method call time=1.0 member=Notify", "   string \"kitty\"", "   uint32 0"]));
        assert!(!done(&["   uint32 2"])); // the close reason, left over after its signal was handled
    }
}
