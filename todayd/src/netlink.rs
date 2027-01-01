//! Event-driven Linux `AF_NETLINK` (`NETLINK_KOBJECT_UEVENT`) socket listener.
//!
//! Blocks cleanly in kernel space until the driver emits a `power_supply` (or
//! `backlight`/`drm`) uevent — zero polling, zero idle CPU wakeups.

use std::io;
use std::mem;
use std::os::unix::io::RawFd;

const NETLINK_KOBJECT_UEVENT: libc::c_int = 15;

pub struct UeventSocket {
    fd: RawFd,
}

impl UeventSocket {
    pub fn open() -> io::Result<Self> {
        let fd = unsafe {
            libc::socket(
                libc::AF_NETLINK,
                libc::SOCK_DGRAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
                NETLINK_KOBJECT_UEVENT,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }

        // Request a modest 64 KB receive buffer (keeps RSS tiny while preventing drops).
        let rcvbuf: libc::c_int = 64 * 1024;
        unsafe {
            libc::setsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_RCVBUF,
                &rcvbuf as *const libc::c_int as *const libc::c_void,
                mem::size_of::<libc::c_int>() as libc::socklen_t,
            );
        }

        let mut addr: libc::sockaddr_nl = unsafe { mem::zeroed() };
        addr.nl_family = libc::AF_NETLINK as libc::sa_family_t;
        addr.nl_pid = unsafe { libc::getpid() as u32 };
        addr.nl_groups = 1; // Kernel uevent broadcast group

        let rc = unsafe {
            libc::bind(
                fd,
                &addr as *const libc::sockaddr_nl as *const libc::sockaddr,
                mem::size_of::<libc::sockaddr_nl>() as libc::socklen_t,
            )
        };
        if rc < 0 {
            let err = io::Error::last_os_error();
            unsafe {
                libc::close(fd);
            }
            return Err(err);
        }

        Ok(Self { fd })
    }

    pub fn raw_fd(&self) -> RawFd {
        self.fd
    }

    /// Drains all currently queued uevent datagrams and returns true if any
    /// belonged to `power_supply`, `backlight`, or `leds`.
    pub fn drain_relevant(&self) -> bool {
        let mut buf = [0u8; 4096];
        let mut relevant = false;
        loop {
            let n = unsafe {
                libc::recv(
                    self.fd,
                    buf.as_mut_ptr() as *mut libc::c_void,
                    buf.len(),
                    0,
                )
            };
            if n <= 0 {
                break;
            }
            if is_relevant_uevent(&buf[..n as usize]) {
                relevant = true;
            }
        }
        relevant
    }
}

impl Drop for UeventSocket {
    fn drop(&mut self) {
        unsafe {
            libc::close(self.fd);
        }
    }
}

pub fn is_relevant_uevent(payload: &[u8]) -> bool {
    for part in payload.split(|&b| b == 0) {
        if part == b"SUBSYSTEM=power_supply"
            || part == b"SUBSYSTEM=backlight"
            || part == b"SUBSYSTEM=drm"
        {
            return true;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn filters_power_supply_uevents() {
        let power = b"change@/devices/platform/battery\0ACTION=change\0SUBSYSTEM=power_supply\0POWER_SUPPLY_CAPACITY=85\0";
        assert!(is_relevant_uevent(power));

        let input = b"change@/devices/virtual/input/input0\0ACTION=change\0SUBSYSTEM=input\0";
        assert!(!is_relevant_uevent(input));
    }
}
