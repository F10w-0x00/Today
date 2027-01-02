//! `todayd`: Ultra-low-memory (~1 MB RSS) event-driven root battery daemon for Today.
//!
//! Architecture:
//! - Listens to Linux `AF_NETLINK` (`NETLINK_KOBJECT_UEVENT`) for zero-polling
//!   `power_supply` / `backlight` events (0.00% idle CPU during screen-off sleep).
//! - Activates an adaptive `timerfd` ONLY while `BatteryStatus::Charging` so
//!   fast-charging wattage/current/temperature curves have smooth resolution,
//!   and disarms the timer immediately upon unplugging.
//! - Appends 32-byte fixed-size checksummed binary records to `events.bin` using
//!   short open-append-close calls so the Android app can atomically `mv` and
//!   ingest logs without SQLite cross-UID SELinux locks.

mod logfmt;
mod netlink;
mod sysfs;

use std::env;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::mem;
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::io::RawFd;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use logfmt::{BatteryRecord, BatteryStatus, TriggerReason};
use netlink::UeventSocket;
use sysfs::SysfsProbe;

const VERSION_STR: &str = "todayd 0.3.1";
const DEFAULT_LOG_PATH: &str = "/data/adb/todayd/events.bin";
const DEFAULT_PID_PATH: &str = "/data/adb/todayd/todayd.pid";
const DEFAULT_CHARGE_INTERVAL_SECS: u64 = 15;
const MIN_SAME_STATE_DISCHARGE_GAP_MS: i64 = 60_000;
const MIN_SAME_STATE_CHARGE_GAP_MS: i64 = 10_000;
const MAX_LOG_FILE_BYTES: u64 = 4 * 1024 * 1024; // 4 MB safety cap (~131k samples)

static STOP_REQUESTED: AtomicBool = AtomicBool::new(false);

extern "C" fn handle_signal(_sig: libc::c_int) {
    STOP_REQUESTED.store(true, Ordering::Relaxed);
}

struct Config {
    log_path: PathBuf,
    pid_path: PathBuf,
    charge_interval_secs: u64,
    once: bool,
    daemon: bool,
}

fn parse_args() -> Config {
    let mut cfg = Config {
        log_path: PathBuf::from(DEFAULT_LOG_PATH),
        pid_path: PathBuf::from(DEFAULT_PID_PATH),
        charge_interval_secs: DEFAULT_CHARGE_INTERVAL_SECS,
        once: false,
        daemon: false,
    };

    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--version" | "-V" => {
                println!("{}", VERSION_STR);
                std::process::exit(0);
            }
            "--once" => cfg.once = true,
            "--daemon" | "-d" => cfg.daemon = true,
            "--log" => {
                if let Some(v) = args.next() {
                    cfg.log_path = PathBuf::from(v);
                }
            }
            "--pid" => {
                if let Some(v) = args.next() {
                    cfg.pid_path = PathBuf::from(v);
                }
            }
            "--charge-interval" => {
                if let Some(v) = args.next() {
                    if let Ok(secs) = v.parse::<u64>() {
                        cfg.charge_interval_secs = secs.clamp(5, 300);
                    }
                }
            }
            _ => {}
        }
    }
    cfg
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn ensure_parent_dir(path: &Path) {
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
}

fn append_record(path: &Path, rec: &BatteryRecord) {
    ensure_parent_dir(path);
    // Safety cap to prevent unbounded disk growth if user never opens the app for months.
    if let Ok(meta) = fs::metadata(path) {
        if meta.len() >= MAX_LOG_FILE_BYTES {
            let backup = path.with_extension("bin.old");
            let _ = fs::rename(path, backup);
        }
    }
    let encoded = rec.encode();
    if let Ok(mut file) = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o644)
        .open(path)
    {
        let _ = file.write_all(&encoded);
    }
}

fn should_emit(prev: Option<BatteryRecord>, curr: BatteryRecord) -> bool {
    let Some(p) = prev else {
        return true;
    };
    if curr.level != p.level
        || curr.status != p.status
        || curr.screen_on != p.screen_on
        || curr.plugged_ac != p.plugged_ac
        || curr.plugged_usb != p.plugged_usb
        || curr.plugged_wireless != p.plugged_wireless
    {
        return true;
    }
    let gap = curr.ts_ms.saturating_sub(p.ts_ms);
    if curr.status == BatteryStatus::Charging {
        gap >= MIN_SAME_STATE_CHARGE_GAP_MS
    } else {
        gap >= MIN_SAME_STATE_DISCHARGE_GAP_MS
    }
}

struct TimerFd {
    fd: RawFd,
    armed: bool,
}

impl TimerFd {
    fn create() -> Option<Self> {
        let fd = unsafe {
            libc::timerfd_create(
                libc::CLOCK_MONOTONIC,
                libc::TFD_NONBLOCK | libc::TFD_CLOEXEC,
            )
        };
        if fd < 0 {
            None
        } else {
            Some(Self { fd, armed: false })
        }
    }

    fn set_interval(&mut self, secs: u64) {
        let want_armed = secs > 0;
        if want_armed == self.armed {
            return;
        }
        let mut spec: libc::itimerspec = unsafe { mem::zeroed() };
        if want_armed {
            spec.it_value.tv_sec = secs as libc::time_t;
            spec.it_interval.tv_sec = secs as libc::time_t;
        }
        unsafe {
            libc::timerfd_settime(self.fd, 0, &spec, std::ptr::null_mut());
        }
        self.armed = want_armed;
    }

    fn drain(&self) {
        let mut expirations: u64 = 0;
        unsafe {
            libc::read(
                self.fd,
                &mut expirations as *mut u64 as *mut libc::c_void,
                mem::size_of::<u64>(),
            );
        }
    }
}

impl Drop for TimerFd {
    fn drop(&mut self) {
        unsafe {
            libc::close(self.fd);
        }
    }
}

fn write_pid_file(path: &Path) {
    ensure_parent_dir(path);
    let pid = unsafe { libc::getpid() };
    let _ = fs::write(path, format!("{}\n", pid));
}

/// Detaches into an independent session (double-fork + setsid + /dev/null stdio)
/// so `su` can return immediately without hanging pipes or killing `todayd` on exit.
fn daemonize() {
    unsafe {
        let pid1 = libc::fork();
        if pid1 < 0 {
            return;
        }
        if pid1 > 0 {
            libc::_exit(0);
        }
        libc::setsid();
        let pid2 = libc::fork();
        if pid2 < 0 {
            libc::_exit(1);
        }
        if pid2 > 0 {
            libc::_exit(0);
        }
        let devnull = libc::open(b"/dev/null\0".as_ptr() as *const libc::c_char, libc::O_RDWR);
        if devnull >= 0 {
            libc::dup2(devnull, 0);
            libc::dup2(devnull, 1);
            libc::dup2(devnull, 2);
            if devnull > 2 {
                libc::close(devnull);
            }
        }
    }
}

fn main() {
    let cfg = parse_args();
    let probe = SysfsProbe::discover();

    if cfg.once {
        match probe.sample(now_ms(), TriggerReason::Startup) {
            Some(r) => {
                println!(
                    "level={} status={:?} screen_on={} screen_known={} current_ua={} voltage_mv={} temp_dc={}",
                    r.level,
                    r.status,
                    r.screen_on,
                    r.screen_known,
                    r.current_ua,
                    r.voltage_mv,
                    r.temp_dc
                );
                std::process::exit(0);
            }
            None => {
                eprintln!("todayd: unable to read battery sysfs");
                std::process::exit(1);
            }
        }
    }

    if cfg.daemon {
        daemonize();
    }

    unsafe {
        libc::signal(libc::SIGTERM, handle_signal as libc::sighandler_t);
        libc::signal(libc::SIGINT, handle_signal as libc::sighandler_t);
        libc::signal(libc::SIGHUP, libc::SIG_IGN);
    }

    write_pid_file(&cfg.pid_path);

    let uevent = match UeventSocket::open() {
        Ok(s) => s,
        Err(e) => {
            eprintln!("todayd: failed to open netlink socket: {}", e);
            std::process::exit(2);
        }
    };
    let mut timer = TimerFd::create();

    let mut last_emitted: Option<BatteryRecord> = None;

    // Emit initial startup snapshot immediately.
    if let Some(rec) = probe.sample(now_ms(), TriggerReason::Startup) {
        append_record(&cfg.log_path, &rec);
        if let Some(t) = timer.as_mut() {
            let secs = if rec.status == BatteryStatus::Charging {
                cfg.charge_interval_secs
            } else {
                0
            };
            t.set_interval(secs);
        }
        last_emitted = Some(rec);
    }

    while !STOP_REQUESTED.load(Ordering::Relaxed) {
        let mut fds = [
            libc::pollfd {
                fd: uevent.raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: timer.as_ref().map(|t| t.fd).unwrap_or(-1),
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        let nfds: libc::nfds_t = if timer.is_some() { 2 } else { 1 };
        let rc = unsafe { libc::poll(fds.as_mut_ptr(), nfds, -1) };
        if rc <= 0 {
            continue;
        }

        let mut reason: Option<TriggerReason> = None;
        if (fds[0].revents & libc::POLLIN) != 0 && uevent.drain_relevant() {
            reason = Some(TriggerReason::Uevent);
        }
        if nfds == 2 && (fds[1].revents & libc::POLLIN) != 0 {
            if let Some(t) = timer.as_ref() {
                t.drain();
            }
            if reason.is_none() {
                reason = Some(TriggerReason::ChargingTimer);
            }
        }

        let Some(trigger) = reason else {
            continue;
        };

        if let Some(rec) = probe.sample(now_ms(), trigger) {
            if let Some(t) = timer.as_mut() {
                let secs = if rec.status == BatteryStatus::Charging {
                    cfg.charge_interval_secs
                } else {
                    0
                };
                t.set_interval(secs);
            }
            if should_emit(last_emitted, rec) {
                append_record(&cfg.log_path, &rec);
                last_emitted = Some(rec);
            }
        }
    }

    if let Some(rec) = probe.sample(now_ms(), TriggerReason::Shutdown) {
        append_record(&cfg.log_path, &rec);
    }
    let _ = fs::remove_file(&cfg.pid_path);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk(ts_ms: i64, level: u8, status: BatteryStatus) -> BatteryRecord {
        BatteryRecord {
            ts_ms,
            level,
            status,
            screen_on: true,
            screen_known: true,
            plugged_ac: status == BatteryStatus::Charging,
            plugged_usb: false,
            plugged_wireless: false,
            reason: TriggerReason::Uevent,
            temp_dc: 350,
            current_ua: 1_000_000,
            voltage_mv: 4100,
            charge_counter_uah: -1,
        }
    }

    #[test]
    fn debounce_logic_never_drops_level_or_status_changes() {
        let a = mk(1_000, 80, BatteryStatus::Discharging);
        assert!(should_emit(None, a));
        // Same state 5s later while discharging -> debounced
        assert!(!should_emit(Some(a), mk(6_000, 80, BatteryStatus::Discharging)));
        // Level dropped 1% 1s later -> emitted immediately!
        assert!(should_emit(Some(a), mk(2_000, 79, BatteryStatus::Discharging)));
        // Charger plugged in 1s later -> emitted immediately!
        assert!(should_emit(Some(a), mk(2_000, 80, BatteryStatus::Charging)));
        // Same level 12s later while charging -> emitted for smooth charging curve!
        let c = mk(10_000, 80, BatteryStatus::Charging);
        assert!(should_emit(Some(c), mk(22_000, 80, BatteryStatus::Charging)));
    }
}
