fn main() {
    tauri_build::try_build(tauri_build::Attributes::new().plugin(
        "player-settings",
        tauri_build::InlinedPlugin::new().commands(&["open_settings"]),
    ))
    .expect("failed to build Tauri application");
}
