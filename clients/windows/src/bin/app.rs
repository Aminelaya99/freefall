//! Freefall for Windows, the desktop app: a window and a tray icon that run
//! `freefall-windows.exe` (see `freefall_windows::app`).
#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(windows)]
fn main() {
    std::process::exit(freefall_windows::app::ui::main());
}

#[cfg(not(windows))]
fn main() {
    eprintln!("freefall-app is the Windows desktop app; it runs on Windows only");
    std::process::exit(2);
}
