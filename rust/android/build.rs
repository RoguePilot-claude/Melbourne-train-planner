fn main() {
    let config = slint_build::CompilerConfiguration::new().with_style("material".into());
    slint_build::compile_with_config("ui/app.slint", config).expect("Slint build failed");

    // Slint's Android backend draws with Skia, compiled C++ that expects the NDK's shared
    // C++ runtime. Link it so the library declares the dependency; build-apk.sh puts
    // libc++_shared.so into the APK next to it.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        println!("cargo:rustc-link-lib=c++_shared");
    }
}
