mod chapters;
mod commands;
mod cover_avif;
mod db;
mod discovery;
mod ebook_archive;
mod ebook_feed;
mod ebook_parse;
mod feed_rules;
mod html_clean;
mod http_server;
mod media;
mod meta;
mod mobi_parse;
mod models;
mod relay_access;
mod relay_backend;
mod relay_host;
mod relay_pairing;
mod scanner;
mod util;
mod web_player;
mod peer_catalog;

use models::{now_ms, ServerInfo};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use tauri::Manager;

pub struct AppState {
    pub db: Arc<db::Db>,
    pub info: Arc<ServerInfo>,
    pub scan_lock: Arc<Mutex<()>>,
    pub cache_dir: PathBuf,
    pub data_dir: PathBuf,
    pub relay: Arc<relay_host::RelayManager>,
    pub feed: Arc<ebook_feed::FeedService>,
    pub archive_manager: Arc<ebook_archive::ArchiveBuildManager>,
}

fn boxed_error(error: impl ToString) -> Box<dyn std::error::Error> {
    error.to_string().into()
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .setup(|app| {
            web_player::configure_voice(app.path().resource_dir().map_err(boxed_error)?);
            let data_dir = app.path().app_data_dir().map_err(boxed_error)?;
            std::fs::create_dir_all(&data_dir).map_err(boxed_error)?;
            let cache_dir = data_dir.join("cache");
            std::fs::create_dir_all(&cache_dir).map_err(boxed_error)?;

            let database =
                Arc::new(db::Db::open(&data_dir.join("library.db")).map_err(boxed_error)?);

            let (device_id, device_name) = {
                let conn = database.lock();
                db::ensure_identity(&conn).map_err(boxed_error)?
            };

            {
                let conn = database.lock();
                let _ = db::refresh_library_version(&conn);
            }

            let (listener, port) = http_server::pick_port_and_listener().map_err(boxed_error)?;
            web_player::configure_window_controls(app.handle(), port)?;
            let info = Arc::new(ServerInfo {
                device_id,
                device_name,
                port,
                started_at: now_ms(),
            });

            let (pair_tx, mut pair_rx) = tokio::sync::mpsc::unbounded_channel();
            let pairing = Arc::new(relay_pairing::PairingState::new(pair_tx));

            let feed = Arc::new(ebook_feed::FeedService::new(cache_dir.clone(), &data_dir));
            let archive_manager = Arc::new(ebook_archive::ArchiveBuildManager::default());

            let http_state = http_server::HttpState {
                db: database.clone(),
                info: info.clone(),
                cache_dir: cache_dir.clone(),
                pairing: pairing.clone(),
                feed: feed.clone(),
            };

            let relay = relay_host::RelayManager::load(
                data_dir.clone(),
                http_state.clone(),
                pairing.clone(),
            );
            let _ = relay.start_if_enabled();
            let relay_for_pairs = relay.clone();
            tauri::async_runtime::spawn(async move {
                while let Some(outcome) = pair_rx.recv().await {
                    relay_for_pairs.authorize_client(outcome);
                }
            });
            eprintln!("[aurora] relay {}", if relay.settings().enabled { "enabled" } else { "disabled" });

            app.manage(AppState {
                db: database.clone(),
                info: info.clone(),
                scan_lock: Arc::new(Mutex::new(())),
                cache_dir,
                data_dir,
                relay,
                feed,
                archive_manager,
            });

            let discovery = discovery::start(&info);
            app.manage(discovery);

            eprintln!(
                "[aurora] library host ready on http://0.0.0.0:{} (device {})",
                info.port, info.device_id
            );
            tauri::async_runtime::spawn(web_player::sync_lan_resources(http_state.clone()));
            tauri::async_runtime::spawn(http_server::serve(listener, http_state));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            commands::list_roots,
            commands::add_root,
            commands::update_root,
            commands::remove_root,
            commands::scan_roots,
            commands::music_library,
            commands::list_audiobooks,
            commands::list_books,
            commands::list_books_page,
            commands::library_stats,
            commands::get_server_info,
            web_player::open_web_player,
            commands::relay_status,
            commands::relay_apply_settings,
            commands::relay_apply_bootstrap,
            commands::relay_start_pairing,
            commands::relay_start_remote_pairing,
            commands::relay_cancel_pairing,
            commands::relay_revoke_device,
            commands::relay_set_device_roots,
            commands::relay_reset_identity,
            commands::relay_reset_encryption,
            commands::get_feed_rules,
            commands::save_feed_rules,
            commands::reset_feed_rules,
            commands::list_ebook_archives,
            commands::preview_ebook_archive_dir,
            commands::import_ebook_archive_dir,
            commands::start_build_ebook_archive,
            commands::cancel_build_ebook_archive,
            commands::delete_ebook_archives,
            commands::reveal_ebook_archive_dir,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Aurora Desktop");
}
