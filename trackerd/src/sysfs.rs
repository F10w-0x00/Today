//! Sysfs readers and cross-OEM battery telemetry normalizer.
//!
//! Reads `/sys/class/power_supply/*` and `/sys/class/backlight/*` using small
//! stack buffers without allocating regexes or extra heaps.

use std::fs;
use std::path::{Path, PathBuf};

use crate::logfmt::{
    BatteryRecord, BatteryStatus, TriggerReason, CURRENT_UNAVAILABLE, TEMP_UNAVAILABLE,
    VALUE_UNAVAILABLE,
};

const BATTERY_DIR: &str = "/sys/class/power_supply/battery";
const POWER_SUPPLY_ROOT: &str = "/sys/class/power_supply";

pub struct SysfsProbe {
    battery_dir: PathBuf,
    backlight_path: Option<PathBuf>,
    ac_dirs: Vec<PathBuf>,
    usb_dirs: Vec<PathBuf>,
    wireless_dirs: Vec<PathBuf>,
}

impl SysfsProbe {
    pub fn discover() -> Self {
        let battery_dir = discover_battery_dir();
        let backlight_path = discover_backlight_path();
        let (ac_dirs, usb_dirs, wireless_dirs) = discover_charger_dirs();
        Self {
            battery_dir,
            backlight_path,
            ac_dirs,
            usb_dirs,
            wireless_dirs,
        }
    }

    pub fn sample(&self, ts_ms: i64, reason: TriggerReason) -> Option<BatteryRecord> {
        let level = read_i64(&self.battery_dir.join("capacity"))?
            .clamp(0, 100) as u8;

        let status = read_trimmed(&self.battery_dir.join("status"))
            .map(|s| parse_status(&s))
            .unwrap_or(BatteryStatus::Unknown);

        let temp_dc = read_i64(&self.battery_dir.join("temp"))
            .map(|v| normalize_temp_dc(v))
            .unwrap_or(TEMP_UNAVAILABLE);

        let voltage_mv = read_i64(&self.battery_dir.join("voltage_now"))
            .map(|v| normalize_voltage_mv(v))
            .unwrap_or(VALUE_UNAVAILABLE);

        let current_ua = read_i64(&self.battery_dir.join("current_now"))
            .map(|raw| normalize_current_ua(raw, status))
            .unwrap_or(CURRENT_UNAVAILABLE);

        let charge_counter_uah = read_i64(&self.battery_dir.join("charge_counter"))
            .map(|v| v.clamp(0, i32::MAX as i64) as i32)
            .unwrap_or(VALUE_UNAVAILABLE);

        let (screen_known, screen_on) = match &self.backlight_path {
            Some(path) => match read_i64(path) {
                Some(b) => (true, b > 0),
                None => (false, false),
            },
            None => (false, false),
        };

        let plugged_ac = any_online(&self.ac_dirs);
        let plugged_usb = any_online(&self.usb_dirs);
        let plugged_wireless = any_online(&self.wireless_dirs);

        Some(BatteryRecord {
            ts_ms,
            level,
            status,
            screen_on,
            screen_known,
            plugged_ac,
            plugged_usb,
            plugged_wireless,
            reason,
            temp_dc,
            current_ua,
            voltage_mv,
            charge_counter_uah,
        })
    }
}

fn discover_battery_dir() -> PathBuf {
    let default = PathBuf::from(BATTERY_DIR);
    if default.join("capacity").exists() {
        return default;
    }
    if let Ok(entries) = fs::read_dir(POWER_SUPPLY_ROOT) {
        for entry in entries.flatten() {
            let p = entry.path();
            if let Some(t) = read_trimmed(&p.join("type")) {
                if t.eq_ignore_ascii_case("Battery") && p.join("capacity").exists() {
                    return p;
                }
            }
        }
    }
    default
}

fn discover_charger_dirs() -> (Vec<PathBuf>, Vec<PathBuf>, Vec<PathBuf>) {
    let mut ac = Vec::new();
    let mut usb = Vec::new();
    let mut wireless = Vec::new();
    if let Ok(entries) = fs::read_dir(POWER_SUPPLY_ROOT) {
        for entry in entries.flatten() {
            let p = entry.path();
            let Some(t) = read_trimmed(&p.join("type")) else {
                continue;
            };
            let lower = t.to_ascii_lowercase();
            if lower.contains("wireless") {
                wireless.push(p);
            } else if lower.contains("usb") {
                usb.push(p);
            } else if lower.contains("mains") || lower == "ac" {
                ac.push(p);
            }
        }
    }
    (ac, usb, wireless)
}

fn discover_backlight_path() -> Option<PathBuf> {
    let candidates = [
        "/sys/class/backlight/panel0-backlight/brightness",
        "/sys/class/leds/lcd-backlight/brightness",
        "/sys/class/backlight/backlight/brightness",
    ];
    for c in candidates {
        let p = PathBuf::from(c);
        if p.exists() {
            return Some(p);
        }
    }
    if let Ok(entries) = fs::read_dir("/sys/class/backlight") {
        for entry in entries.flatten() {
            let p = entry.path().join("brightness");
            if p.exists() {
                return Some(p);
            }
        }
    }
    None
}

fn any_online(dirs: &[PathBuf]) -> bool {
    dirs.iter()
        .any(|d| read_i64(&d.join("online")).unwrap_or(0) > 0)
}

fn read_trimmed(path: &Path) -> Option<String> {
    fs::read_to_string(path).ok().map(|s| s.trim().to_string())
}

fn read_i64(path: &Path) -> Option<i64> {
    read_trimmed(path)?.parse::<i64>().ok()
}

pub fn parse_status(s: &str) -> BatteryStatus {
    match s.trim() {
        "Charging" => BatteryStatus::Charging,
        "Discharging" => BatteryStatus::Discharging,
        "Full" => BatteryStatus::Full,
        "Not charging" => BatteryStatus::NotCharging,
        _ => BatteryStatus::Unknown,
    }
}

/// Normalize kernel voltage_now (usually µV like 4215000, rarely mV like 4215) to mV.
pub fn normalize_voltage_mv(raw: i64) -> i32 {
    if raw <= 0 {
        return VALUE_UNAVAILABLE;
    }
    let mv = if raw > 100_000 { raw / 1000 } else { raw };
    mv.clamp(0, 30_000) as i32
}

/// Normalize kernel battery temp (usually tenths of °C like 365; rarely milli-°C like 36500).
pub fn normalize_temp_dc(raw: i64) -> i16 {
    let dc = if raw.abs() > 1_500 { raw / 100 } else { raw };
    dc.clamp(-400, 1_200) as i16
}

/// Normalize cross-OEM `current_now` to signed µA (+charging, -discharging).
///
/// OEM kernels disagree on two things:
/// 1. Unit: most Qualcomm/AOSP report µA (e.g. 2_400_000), while some MediaTek/Samsung
///    devices report mA (e.g. 2_400). Values with 0 < |raw| <= 15_000 are scaled to µA.
/// 2. Sign: some kernels report negative while charging, others positive.
///    We align the sign with the authoritative `BatteryStatus`.
pub fn normalize_current_ua(raw: i64, status: BatteryStatus) -> i32 {
    let abs_raw = raw.saturating_abs();
    let ua_mag: i64 = if abs_raw > 0 && abs_raw <= 15_000 {
        abs_raw.saturating_mul(1_000)
    } else {
        abs_raw
    };
    let clamped = ua_mag.min(i32::MAX as i64) as i32;
    match status {
        BatteryStatus::Charging => clamped,
        BatteryStatus::Discharging => -clamped,
        _ => {
            if raw < 0 {
                -clamped
            } else {
                clamped
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_oem_current_units_and_signs() {
        // Qualcomm µA negative-when-charging quirk -> positive µA
        assert_eq!(
            normalize_current_ua(-3_250_000, BatteryStatus::Charging),
            3_250_000
        );
        // MediaTek mA positive-when-discharging quirk -> negative µA
        assert_eq!(
            normalize_current_ua(420, BatteryStatus::Discharging),
            -420_000
        );
        // Standard µA discharging
        assert_eq!(
            normalize_current_ua(-380_000, BatteryStatus::Discharging),
            -380_000
        );
        // Fast charge 12A reported in mA
        assert_eq!(
            normalize_current_ua(12_000, BatteryStatus::Charging),
            12_000_000
        );
    }

    #[test]
    fn normalizes_voltage_and_temp() {
        assert_eq!(normalize_voltage_mv(4_215_000), 4215);
        assert_eq!(normalize_voltage_mv(4215), 4215);
        assert_eq!(normalize_temp_dc(365), 365);
        assert_eq!(normalize_temp_dc(36_500), 365);
    }
}
