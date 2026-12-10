// Reads the SkyBz version and protocol version from the repository's gradle.properties so the backend reports exactly
// what the Java build does.
use std::fs;

fn main() {
    let path = "../gradle.properties";
    println!("cargo:rerun-if-changed={path}");
    let text = fs::read_to_string(path).unwrap_or_default();
    let mut version = "dev".to_string();
    let mut protocol = "1".to_string();
    for line in text.lines() {
        let line = line.trim();
        if let Some(v) = line.strip_prefix("skybz_version=") {
            version = v.trim().to_string();
        }
        if let Some(v) = line.strip_prefix("protocol_version=") {
            protocol = v.trim().to_string();
        }
    }
    println!("cargo:rustc-env=SKYBZ_VERSION={version}");
    println!("cargo:rustc-env=SKYBZ_PROTOCOL={protocol}");
}
