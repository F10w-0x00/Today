//! 32-byte fixed-size Little-Endian binary event record shared between
//! `trackerd` (Rust) and the Today Android app (Kotlin).
//!
//! Layout (32 bytes total):
//! - [0..2]   magic:              [0x54, 0x44] ("TD")
//! - [2]      version:            u8 = 1
//! - [3]      flags:              u8
//!                                  bit 0:    screen_on (1 = on, 0 = off)
//!                                  bit 1..3: battery status (0=Unknown, 1=Charging, 2=Discharging, 3=Full, 4=NotCharging)
//!                                  bit 4:    plugged_ac
//!                                  bit 5:    plugged_usb
//!                                  bit 6:    plugged_wireless
//!                                  bit 7:    screen_known (1 = sysfs backlight readable, 0 = unknown)
//! - [4..12]  ts_ms:              i64 (Unix epoch millis)
//! - [12]     level:              u8  (0..=100)
//! - [13]     reason:             u8  (1=Startup, 2=Uevent, 3=ChargingTimer, 4=Shutdown)
//! - [14..16] temp_dc:            i16 (tenths of °C, e.g. 365 = 36.5°C; i16::MIN = unavailable)
//! - [16..20] current_ua:         i32 (normalized µA, +charging / -discharging; i32::MIN = unavailable)
//! - [20..24] voltage_mv:         i32 (millivolts; -1 = unavailable)
//! - [24..28] charge_counter_uah: i32 (µAh; -1 = unavailable)
//! - [28..32] checksum:           u32 (FNV-1a 32-bit over bytes [0..28])

pub const RECORD_SIZE: usize = 32;
pub const MAGIC: [u8; 2] = [0x54, 0x44]; // "TD"
pub const VERSION: u8 = 1;

pub const TEMP_UNAVAILABLE: i16 = i16::MIN;
pub const CURRENT_UNAVAILABLE: i32 = i32::MIN;
pub const VALUE_UNAVAILABLE: i32 = -1;

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BatteryStatus {
    Unknown = 0,
    Charging = 1,
    Discharging = 2,
    Full = 3,
    NotCharging = 4,
}

impl BatteryStatus {
    pub fn from_bits(v: u8) -> Self {
        match v & 0x07 {
            1 => Self::Charging,
            2 => Self::Discharging,
            3 => Self::Full,
            4 => Self::NotCharging,
            _ => Self::Unknown,
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TriggerReason {
    Startup = 1,
    Uevent = 2,
    ChargingTimer = 3,
    Shutdown = 4,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BatteryRecord {
    pub ts_ms: i64,
    pub level: u8,
    pub status: BatteryStatus,
    pub screen_on: bool,
    pub screen_known: bool,
    pub plugged_ac: bool,
    pub plugged_usb: bool,
    pub plugged_wireless: bool,
    pub reason: TriggerReason,
    pub temp_dc: i16,
    pub current_ua: i32,
    pub voltage_mv: i32,
    pub charge_counter_uah: i32,
}

impl BatteryRecord {
    pub fn encode(&self) -> [u8; RECORD_SIZE] {
        let mut buf = [0u8; RECORD_SIZE];
        buf[0] = MAGIC[0];
        buf[1] = MAGIC[1];
        buf[2] = VERSION;

        let mut flags: u8 = 0;
        if self.screen_on {
            flags |= 1 << 0;
        }
        flags |= ((self.status as u8) & 0x07) << 1;
        if self.plugged_ac {
            flags |= 1 << 4;
        }
        if self.plugged_usb {
            flags |= 1 << 5;
        }
        if self.plugged_wireless {
            flags |= 1 << 6;
        }
        if self.screen_known {
            flags |= 1 << 7;
        }
        buf[3] = flags;

        buf[4..12].copy_from_slice(&self.ts_ms.to_le_bytes());
        buf[12] = self.level.min(100);
        buf[13] = self.reason as u8;
        buf[14..16].copy_from_slice(&self.temp_dc.to_le_bytes());
        buf[16..20].copy_from_slice(&self.current_ua.to_le_bytes());
        buf[20..24].copy_from_slice(&self.voltage_mv.to_le_bytes());
        buf[24..28].copy_from_slice(&self.charge_counter_uah.to_le_bytes());

        let crc = fnv1a_32(&buf[0..28]);
        buf[28..32].copy_from_slice(&crc.to_le_bytes());
        buf
    }

    pub fn decode(buf: &[u8; RECORD_SIZE]) -> Option<Self> {
        if buf[0] != MAGIC[0] || buf[1] != MAGIC[1] || buf[2] != VERSION {
            return None;
        }
        let stored_crc = u32::from_le_bytes([buf[28], buf[29], buf[30], buf[31]]);
        if stored_crc != fnv1a_32(&buf[0..28]) {
            return None;
        }
        let flags = buf[3];
        let reason = match buf[13] {
            1 => TriggerReason::Startup,
            2 => TriggerReason::Uevent,
            3 => TriggerReason::ChargingTimer,
            4 => TriggerReason::Shutdown,
            _ => TriggerReason::Uevent,
        };
        Some(Self {
            ts_ms: i64::from_le_bytes([
                buf[4], buf[5], buf[6], buf[7], buf[8], buf[9], buf[10], buf[11],
            ]),
            level: buf[12],
            status: BatteryStatus::from_bits(flags >> 1),
            screen_on: (flags & (1 << 0)) != 0,
            plugged_ac: (flags & (1 << 4)) != 0,
            plugged_usb: (flags & (1 << 5)) != 0,
            plugged_wireless: (flags & (1 << 6)) != 0,
            screen_known: (flags & (1 << 7)) != 0,
            reason,
            temp_dc: i16::from_le_bytes([buf[14], buf[15]]),
            current_ua: i32::from_le_bytes([buf[16], buf[17], buf[18], buf[19]]),
            voltage_mv: i32::from_le_bytes([buf[20], buf[21], buf[22], buf[23]]),
            charge_counter_uah: i32::from_le_bytes([buf[24], buf[25], buf[26], buf[27]]),
        })
    }
}

pub fn fnv1a_32(data: &[u8]) -> u32 {
    let mut hash: u32 = 0x811c_9dc5;
    for &b in data {
        hash ^= b as u32;
        hash = hash.wrapping_mul(0x0100_0193);
    }
    hash
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_record_and_checksum() {
        let rec = BatteryRecord {
            ts_ms: 1_798_812_345_678,
            level: 83,
            status: BatteryStatus::Charging,
            screen_on: true,
            screen_known: true,
            plugged_ac: true,
            plugged_usb: false,
            plugged_wireless: false,
            reason: TriggerReason::ChargingTimer,
            temp_dc: 382,
            current_ua: 4_850_000,
            voltage_mv: 4312,
            charge_counter_uah: 3_920_000,
        };
        let encoded = rec.encode();
        assert_eq!(encoded.len(), RECORD_SIZE);
        let decoded = BatteryRecord::decode(&encoded).expect("valid decode");
        assert_eq!(decoded, rec);

        // Corrupt one byte -> must fail checksum
        let mut corrupted = encoded;
        corrupted[12] ^= 0x01;
        assert!(BatteryRecord::decode(&corrupted).is_none());
    }
}
