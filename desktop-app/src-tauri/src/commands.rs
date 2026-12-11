use crate::db;
use crate::models::{
    AudiobookDto, BookDto, LibraryStats, MusicLibrary, RootInfo, ScanProgress, ScanSummary,
};
use crate::scanner;
use crate::AppState;
use serde_json::json;
use tauri::{AppHandle, Emitter, State};

type CmdResult<T> = Result<T, String>;

async fn blocking<T, F>(f: F) -> CmdResult<T>
where
    T: Send + 'static,
    F: FnOnce() -> anyhow::Result<T> + Send + 'static,
{
    match tauri::async_runtime::spawn_blocking(f).await {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(err)) => Err(err.to_string()),
        Err(err) => Err(err.to_string()),
    }
}

#[tauri::command]
pub async fn list_roots(state: State<'_, AppState>) -> CmdResult<Vec<RootInfo>> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::list_roots(&conn)
    })
    .await
}

#[tauri::command]
pub async fn add_root(
    state: State<'_, AppState>,
    path: String,
    kind: String,
    music_mode: Option<String>,
    display_name: Option<String>,
    fast_scan: Option<bool>,
) -> CmdResult<RootInfo> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::add_root(
            &conn,
            &path,
            &kind,
            music_mode.as_deref(),
            display_name.as_deref(),
            fast_scan.unwrap_or(false),
        )
    })
    .await
}

#[tauri::command]
pub async fn update_root(
    state: State<'_, AppState>,
    id: i64,
    display_name: Option<String>,
    music_mode: Option<String>,
    fast_scan: Option<bool>,
) -> CmdResult<RootInfo> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::update_root(
            &conn,
            id,
            display_name.as_deref(),
            music_mode.as_deref(),
            fast_scan,
        )
    })
    .await
}

#[tauri::command]
pub async fn remove_root(state: State<'_, AppState>, id: i64) -> CmdResult<()> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::remove_root(&conn, id)
    })
    .await
}

#[tauri::command]
pub async fn scan_roots(
    app: AppHandle,
    state: State<'_, AppState>,
    ids: Vec<i64>,
    force: Option<bool>,
) -> CmdResult<Vec<ScanSummary>> {
    let db = state.db.clone();
    let scan_lock = state.scan_lock.clone();
    let force = force.unwrap_or(false);
    let result =
        tauri::async_runtime::spawn_blocking(move || -> anyhow::Result<Vec<ScanSummary>> {
            let _guard = scan_lock
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let mut summaries = Vec::new();
            for id in ids {
                let handle = app.clone();
                let summary = scanner::scan_root(&db, id, force, move |progress: ScanProgress| {
                    let _ = handle.emit("scan:progress", &progress);
                })?;
                let _ = app.emit("scan:done", &summary);
                summaries.push(summary);
            }
            Ok(summaries)
        })
        .await;

    match result {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(err)) => Err(err.to_string()),
        Err(err) => Err(err.to_string()),
    }
}

#[tauri::command]
pub async fn music_library(state: State<'_, AppState>) -> CmdResult<MusicLibrary> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::music_library(&conn)
    })
    .await
}

#[tauri::command]
pub async fn list_audiobooks(state: State<'_, AppState>) -> CmdResult<Vec<AudiobookDto>> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::audiobooks(&conn)
    })
    .await
}

#[tauri::command]
pub async fn list_books(state: State<'_, AppState>) -> CmdResult<Vec<BookDto>> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::books(&conn)
    })
    .await
}

#[tauri::command]
pub async fn list_books_page(
    state: State<'_, AppState>,
    root_id: Option<i64>,
    query: Option<String>,
    offset: Option<i64>,
    limit: Option<i64>,
) -> CmdResult<crate::models::BookPage> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::books_page(
            &conn,
            root_id,
            query.as_deref().unwrap_or(""),
            offset.unwrap_or(0),
            limit.unwrap_or(100),
        )
    })
    .await
}

#[tauri::command]
pub async fn library_stats(state: State<'_, AppState>) -> CmdResult<LibraryStats> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::stats(&conn)
    })
    .await
}

#[tauri::command]
pub fn get_server_info(state: State<'_, AppState>) -> serde_json::Value {
    let info = &state.info;
    json!({
        "deviceId": info.device_id.clone(),
        "deviceName": info.device_name.clone(),
        "port": info.port,
        "baseUrl": format!("http://127.0.0.1:{}", info.port),
        "lanUrl": format!("http://{}:{}", crate::discovery::local_ipv4(), info.port),
        "startedAt": info.started_at,
    })
}

// ------------------------------------------------------------- public relay

#[tauri::command]
pub fn relay_status(state: State<'_, AppState>) -> serde_json::Value {
    state.relay.status()
}

#[tauri::command]
pub fn relay_apply_settings(
    state: State<'_, AppState>,
    settings: crate::relay_host::RelaySettings,
) -> CmdResult<serde_json::Value> {
    state.relay.apply(settings).map_err(|err| err.to_string())?;
    Ok(state.relay.status())
}

#[tauri::command]
pub fn relay_apply_bootstrap(
    state: State<'_, AppState>,
    line: String,
) -> CmdResult<serde_json::Value> {
    state
        .relay
        .apply_bootstrap(&line)
        .map_err(|err| err.to_string())?;
    Ok(state.relay.status())
}

#[tauri::command]
pub fn relay_start_pairing(
    state: State<'_, AppState>,
    label: String,
) -> CmdResult<serde_json::Value> {
    state
        .relay
        .start_pairing(&label)
        .map_err(|err| err.to_string())
}

#[tauri::command]
pub fn relay_start_remote_pairing(
    state: State<'_, AppState>,
    label: String,
    ttl_minutes: u64,
) -> CmdResult<serde_json::Value> {
    state
        .relay
        .start_remote_pairing(&label, ttl_minutes)
        .map_err(|err| err.to_string())
}

#[tauri::command]
pub fn relay_cancel_pairing(state: State<'_, AppState>) {
    state.relay.cancel_pairing();
}

#[tauri::command]
pub fn relay_revoke_device(
    state: State<'_, AppState>,
    id: String,
) -> CmdResult<serde_json::Value> {
    state
        .relay
        .revoke_device(&id)
        .map_err(|err| err.to_string())?;
    Ok(state.relay.status())
}

#[tauri::command]
pub fn relay_set_device_roots(
    state: State<'_, AppState>,
    id: String,
    roots: Vec<i64>,
) -> CmdResult<serde_json::Value> {
    state
        .relay
        .set_device_roots(&id, roots)
        .map_err(|err| err.to_string())?;
    Ok(state.relay.status())
}

#[tauri::command]
pub fn relay_reset_identity(state: State<'_, AppState>) -> CmdResult<serde_json::Value> {
    state
        .relay
        .reset_identity()
        .map_err(|err| err.to_string())?;
    Ok(state.relay.status())
}

#[tauri::command]
pub fn relay_reset_encryption(state: State<'_, AppState>) -> CmdResult<serde_json::Value> {
    state
        .relay
        .reset_encryption()
        .map_err(|err| err.to_string())?;
    Ok(state.relay.status())
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FeedRulesView {
    script: String,
    default_script: String,
}

fn feed_rules_view(state: &AppState) -> FeedRulesView {
    FeedRulesView {
        script: state.feed.rules(),
        default_script: crate::feed_rules::DEFAULT_RULES.to_string(),
    }
}

#[tauri::command]
pub fn get_feed_rules(state: State<'_, AppState>) -> FeedRulesView {
    feed_rules_view(&state)
}

#[tauri::command]
pub fn save_feed_rules(state: State<'_, AppState>, script: String) -> CmdResult<FeedRulesView> {
    state
        .feed
        .set_rules(&script)
        .map_err(|err| err.to_string())?;
    Ok(feed_rules_view(&state))
}

#[tauri::command]
pub fn reset_feed_rules(state: State<'_, AppState>) -> CmdResult<FeedRulesView> {
    state.feed.reset_rules().map_err(|err| err.to_string())?;
    Ok(feed_rules_view(&state))
}

// ------------------------------------------------------------- ebook archives

#[tauri::command]
pub async fn preview_ebook_archive_dir(
    path: String,
) -> CmdResult<Vec<crate::ebook_archive::ArchiveLibraryPreview>> {
    blocking(move || crate::ebook_archive::scan_archive_dir(std::path::Path::new(&path), 5)).await
}

#[tauri::command]
pub async fn import_ebook_archive_dir(
    state: State<'_, AppState>,
    path: String,
    compute_sha256: Option<bool>,
) -> CmdResult<crate::ebook_archive::ArchiveImportSummary> {
    let compute_sha256 = compute_sha256.unwrap_or(false);
    let db = state.db.clone();
    blocking(move || {
        let previews = crate::ebook_archive::scan_archive_dir(std::path::Path::new(&path), 5)?;
        let conn = db.lock();
        let mut roots = Vec::new();
        let mut imported_shards = 0usize;
        for library in previews {
            // Prefer the original source folder recorded inside the shard so
            // the restored root can still be scanned/rebuilt later. Old
            // archives have no such key, so fall back to the shard folder.
            let root_path = library
                .source_root_path
                .as_deref()
                .filter(|p| std::path::Path::new(p).is_dir())
                .map(|p| p.to_string())
                .unwrap_or_else(|| library.dir.clone());
            let (root, created) =
                db::ensure_book_root(&conn, &root_path, &library.library_name)?;

            let mut records = Vec::with_capacity(library.shards.len());
            for shard in &library.shards {
                let sha256 = if compute_sha256 {
                    crate::ebook_archive::sha256_file_hex(std::path::Path::new(
                        &shard.file_path,
                    ))?
                } else {
                    String::new()
                };
                records.push(crate::ebook_archive::ArchiveShardRecord {
                    id: format!("{}:{}", library.group_id, shard.shard_index),
                    root_id: root.id,
                    group_id: library.group_id.clone(),
                    shard_index: shard.shard_index,
                    shard_total: library.shard_total,
                    file_path: shard.file_path.clone(),
                    file_name: shard.file_name.clone(),
                    book_count: shard.book_count,
                    readable_books: shard.readable_books,
                    size_bytes: shard.size_bytes,
                    sha256,
                    built_at: shard.built_at,
                });
            }
            imported_shards += records.len();
            db::upsert_group_archives(&conn, root.id, &library.group_id, &records)?;
            roots.push(crate::ebook_archive::ArchiveImportRoot {
                root_id: root.id,
                display_name: root.display_name,
                path: root.path,
                created,
                shard_count: records.len(),
                book_count: library.book_count,
                missing_shards: library.missing_shards,
            });
        }
        Ok(crate::ebook_archive::ArchiveImportSummary {
            roots,
            imported_shards,
        })
    })
    .await
}

#[tauri::command]
pub async fn list_ebook_archives(
    state: State<'_, AppState>,
    root_id: Option<i64>,
) -> CmdResult<Vec<crate::ebook_archive::ArchiveShardRecord>> {
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        db::list_archives(&conn, root_id)
    })
    .await
}

#[tauri::command]
pub async fn start_build_ebook_archive(
    app: AppHandle,
    state: State<'_, AppState>,
    root_id: i64,
    shard_size_mb: Option<u64>,
    avif_quality: Option<f32>,
    output_dir: Option<String>,
    resume: Option<bool>,
) -> CmdResult<crate::ebook_archive::ArchiveBuildSummary> {
    let root = {
        let db = state.db.clone();
        blocking(move || {
            let conn = db.lock();
            db::get_root(&conn, root_id)
        })
        .await?
    };
    if root.kind != crate::models::KIND_BOOK {
        return Err("只能为书籍目录构建离线压缩书库".into());
    }

    let resume = resume.unwrap_or(false);

    // Resume is driven by the shard rows registered for this root, not only by
    // whatever happens to be inside `output_dir`. This is what allows a
    // restored archive or an archive moved to another disk to continue.
    let existing_shards = if resume {
        let db = state.db.clone();
        blocking(move || {
            let conn = db.lock();
            db::list_archives(&conn, Some(root_id))
        })
        .await?
    } else {
        Vec::new()
    };

    let cancel = state
        .archive_manager
        .try_start(root_id)
        .map_err(|e| e.to_string())?;
    let out_dir = output_dir
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| state.data_dir.join("archives").join(format!("root_{root_id}")));
    let shard_bytes = shard_size_mb
        .map(|mb| mb.clamp(64, 4096) * 1024 * 1024)
        .unwrap_or(crate::ebook_archive::DEFAULT_SHARD_SIZE_BYTES);
    let quality = avif_quality.unwrap_or(crate::ebook_archive::DEFAULT_AVIF_QUALITY);

    let options = crate::ebook_archive::ArchiveBuildOptions {
        root_id,
        library_name: root.display_name,
        root_path: std::path::PathBuf::from(&root.path),
        output_dir: out_dir,
        shard_size_bytes: shard_bytes,
        avif_max_px: crate::ebook_archive::DEFAULT_AVIF_MAX_PX,
        avif_quality: quality,
        resume,
        existing_shards,
    };

    let db = state.db.clone();
    let db_shards = db.clone();
    let manager = state.archive_manager.clone();
    let res = tauri::async_runtime::spawn_blocking(move || {
        if !resume {
            // A full rebuild owns the old shards: clear their rows and files
            // before starting over. Resume runs never touch existing files.
            let conn = db.lock();
            if let Err(err) = db::delete_root_archives(&conn, root_id) {
                drop(conn);
                manager.finish(root_id);
                return Err(err);
            }
        }

        let handle = app.clone();
        let result = crate::ebook_archive::build_root_archive(
            &options,
            cancel,
            move |p| {
                let _ = handle.emit("archive:progress", &p);
            },
            move |group_id, shards| {
                if shards.is_empty() {
                    return Ok(());
                }
                let conn = db_shards.lock();
                db::upsert_group_archives_preserving_sha(&conn, root_id, group_id, shards)
            },
        );
        manager.finish(root_id);
        match result {
            Ok(summary) => {
                if !summary.cancelled {
                    // Rewrite the complete shard list once the run finishes.
                    // On a resumed run this also drops rows left behind by an
                    // older group that was not adopted, and on a "continue"
                    // that found nothing it prevents stale rows from lingering.
                    let conn = db.lock();
                    db::replace_root_archives_preserving_sha(&conn, root_id, &summary.shards)?;
                }
                let _ = app.emit("archive:done", &summary);
                Ok(summary)
            }
            Err(err) => Err(err),
        }
    })
    .await;

    match res {
        Ok(Ok(summary)) => Ok(summary),
        Ok(Err(err)) => Err(err.to_string()),
        Err(err) => Err(err.to_string()),
    }
}

#[tauri::command]
pub fn cancel_build_ebook_archive(state: State<'_, AppState>, root_id: i64) -> bool {
    state.archive_manager.cancel(root_id)
}

#[tauri::command]
pub async fn delete_ebook_archives(
    state: State<'_, AppState>,
    root_id: i64,
) -> CmdResult<usize> {
    if state.archive_manager.is_running(root_id) {
        return Err("请先取消正在进行的构建".into());
    }
    let db = state.db.clone();
    blocking(move || {
        let conn = db.lock();
        let removed = db::delete_root_archives(&conn, root_id)?;
        Ok(removed.len())
    })
    .await
}

#[tauri::command]
pub async fn reveal_ebook_archive_dir(
    state: State<'_, AppState>,
    root_id: i64,
) -> CmdResult<()> {
    let db = state.db.clone();
    let default_dir = state.data_dir.join("archives").join(format!("root_{root_id}"));
    let target = blocking(move || {
        let conn = db.lock();
        let list = db::list_archives(&conn, Some(root_id))?;
        let dir = list
            .first()
            .and_then(|s| std::path::Path::new(&s.file_path).parent())
            .map(|p| p.to_path_buf())
            .unwrap_or(default_dir);
        Ok(dir)
    })
    .await?;

    if !target.exists() {
        return Err("尚未生成压缩书库目录".into());
    }
    #[cfg(target_os = "macos")]
    let status = std::process::Command::new("open").arg(&target).status();
    #[cfg(target_os = "windows")]
    let status = std::process::Command::new("explorer").arg(&target).status();
    #[cfg(all(unix, not(target_os = "macos")))]
    let status = std::process::Command::new("xdg-open").arg(&target).status();

    match status {
        Ok(s) if s.success() => Ok(()),
        Ok(s) => Err(format!("打开目录失败: exit {s}")),
        Err(e) => Err(format!("打开目录失败: {e}")),
    }
}
