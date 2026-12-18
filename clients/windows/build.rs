//! Embeds packaging/freefall-app.manifest in freefall-app.exe when linking
//! with MSVC (the release and MSI builds): Common Controls 6 for modern
//! controls, DPI awareness, asInvoker. Other targets build without it.
//! No dependencies, no generated code.

fn main() {
    println!("cargo:rerun-if-changed=packaging/freefall-app.manifest");
    let windows = std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows");
    let msvc = std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc");
    if windows && msvc {
        let dir = std::env::var("CARGO_MANIFEST_DIR").expect("cargo sets CARGO_MANIFEST_DIR");
        let manifest = std::path::Path::new(&dir)
            .join("packaging")
            .join("freefall-app.manifest");
        println!("cargo:rustc-link-arg-bin=freefall-app=/MANIFEST:EMBED");
        println!(
            "cargo:rustc-link-arg-bin=freefall-app=/MANIFESTINPUT:{}",
            manifest.display()
        );
    }
}
