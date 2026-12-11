use crate::models::*;
use crate::util::{self, sha1_hex};
use anyhow::{anyhow, Context, Result};
use rusqlite::{params, Connection, OptionalExtension};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

const SCHEMA: &str = r#"
CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS roots (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    path         TEXT NOT NULL,
    kind         TEXT NOT NULL CHECK (kind IN ('music','audiobook','book','video')),
    music_mode   TEXT,
    fast_scan    INTEGER NOT NULL DEFAULT 0,
    display_name TEXT NOT NULL,
    created_at   INTEGER NOT NULL,
    last_scan_at INTEGER,
    scan_token   INTEGER NOT NULL DEFAULT 0,
    item_count   INTEGER NOT NULL DEFAULT 0,
    scan_state   TEXT NOT NULL DEFAULT 'idle',
    UNIQUE (path, kind)
);

CREATE TABLE IF NOT EXISTS tracks (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    root_id      INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
    path         TEXT NOT NULL,
    rel_path     TEXT NOT NULL,
    file_name    TEXT NOT NULL,
    title        TEXT NOT NULL,
    artist       TEXT NOT NULL DEFAULT '',
    album        TEXT NOT NULL DEFAULT '',
    album_artist TEXT NOT NULL DEFAULT '',
    genre        TEXT NOT NULL DEFAULT '',
    year         INTEGER NOT NULL DEFAULT 0,
    duration_sec INTEGER NOT NULL DEFAULT 0,
    track_no     INTEGER NOT NULL DEFAULT 0,
    disc_no      INTEGER NOT NULL DEFAULT 0,
    size         INTEGER NOT NULL DEFAULT 0,
    mtime        INTEGER NOT NULL DEFAULT 0,
    from_video   INTEGER NOT NULL DEFAULT 0,
    has_art      INTEGER NOT NULL DEFAULT 0,
    art_key      TEXT,
    sort_path    TEXT NOT NULL DEFAULT '',
    scan_token   INTEGER NOT NULL DEFAULT 0,
    start_ms     INTEGER NOT NULL DEFAULT 0,
    end_ms       INTEGER NOT NULL DEFAULT 0,
    media_id     TEXT NOT NULL DEFAULT '',
    cue_path     TEXT NOT NULL DEFAULT '',
    cue_mtime    INTEGER NOT NULL DEFAULT 0,
    added_at     INTEGER NOT NULL DEFAULT 0,
    UNIQUE (root_id, path, start_ms)
);
CREATE INDEX IF NOT EXISTS idx_tracks_root ON tracks(root_id);
CREATE INDEX IF NOT EXISTS idx_tracks_artist ON tracks(artist COLLATE NOCASE, album COLLATE NOCASE);
CREATE INDEX IF NOT EXISTS idx_tracks_album ON tracks(album COLLATE NOCASE);
CREATE INDEX IF NOT EXISTS idx_tracks_scan ON tracks(root_id, scan_token);
CREATE INDEX IF NOT EXISTS idx_tracks_media_id ON tracks(media_id);

CREATE TABLE IF NOT EXISTS audiobooks (
    id            TEXT PRIMARY KEY,
    root_id       INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
    rel_path      TEXT NOT NULL,
    dir_path      TEXT NOT NULL,
    title         TEXT NOT NULL,
    chapter_count INTEGER NOT NULL DEFAULT 0,
    duration_sec  INTEGER NOT NULL DEFAULT 0,
    has_art       INTEGER NOT NULL DEFAULT 0,
    scan_token    INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_audiobooks_root ON audiobooks(root_id);

CREATE TABLE IF NOT EXISTS audiobook_chapters (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    book_id      TEXT NOT NULL REFERENCES audiobooks(id) ON DELETE CASCADE,
    path         TEXT NOT NULL,
    rel_path     TEXT NOT NULL,
    file_name    TEXT NOT NULL,
    title        TEXT NOT NULL,
    track_no     INTEGER NOT NULL DEFAULT 0,
    duration_sec INTEGER NOT NULL DEFAULT 0,
    size         INTEGER NOT NULL DEFAULT 0,
    mtime        INTEGER NOT NULL DEFAULT 0,
    from_video   INTEGER NOT NULL DEFAULT 0,
    scan_token   INTEGER NOT NULL DEFAULT 0,
    start_ms     INTEGER NOT NULL DEFAULT 0,
    end_ms       INTEGER NOT NULL DEFAULT 0,
    cue_path     TEXT NOT NULL DEFAULT '',
    cue_mtime    INTEGER NOT NULL DEFAULT 0,
    UNIQUE (path, start_ms)
);
CREATE INDEX IF NOT EXISTS idx_chapters_book ON audiobook_chapters(book_id);
CREATE INDEX IF NOT EXISTS idx_chapters_path ON audiobook_chapters(path);

CREATE TABLE IF NOT EXISTS books (
    path      TEXT PRIMARY KEY,
    root_id   INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
    rel_path  TEXT NOT NULL,
    file_name TEXT NOT NULL,
    title     TEXT NOT NULL,
    author    TEXT NOT NULL DEFAULT '',
    size      INTEGER NOT NULL DEFAULT 0,
    mtime     INTEGER NOT NULL DEFAULT 0,
    format    TEXT NOT NULL,
    has_cover INTEGER NOT NULL DEFAULT 0,
    meta_scanned INTEGER NOT NULL DEFAULT 1,
    scan_token INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_books_root ON books(root_id);
-- Paginated desktop listing sorts by title; without these indexes SQLite has
-- to sort the whole table on every page for 100k+ book roots.
CREATE INDEX IF NOT EXISTS idx_books_title
    ON books(title COLLATE NOCASE, rel_path COLLATE NOCASE);
CREATE INDEX IF NOT EXISTS idx_books_root_title
    ON books(root_id, title COLLATE NOCASE, rel_path COLLATE NOCASE);

CREATE TABLE IF NOT EXISTS art (
    key  TEXT PRIMARY KEY,
    mime TEXT NOT NULL,
    data BLOB NOT NULL,
    size INTEGER NOT NULL DEFAULT 0
);
"#;

/// Short-video index. Only file names are recorded: no container parsing, no
/// ffprobe. Clients read the real resolution from their own player.
const VIDEO_SCHEMA: &str = r#"
CREATE TABLE IF NOT EXISTS videos (
    path       TEXT PRIMARY KEY,
    root_id    INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
    rel_path   TEXT NOT NULL,
    dir_path   TEXT NOT NULL DEFAULT '',
    file_name  TEXT NOT NULL,
    title      TEXT NOT NULL,
    size       INTEGER NOT NULL DEFAULT 0,
    mtime      INTEGER NOT NULL DEFAULT 0,
    ext        TEXT NOT NULL,
    scan_token INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_videos_root ON videos(root_id);
CREATE INDEX IF NOT EXISTS idx_videos_dir ON videos(root_id, dir_path);

CREATE TABLE IF NOT EXISTS video_dirs (
    root_id     INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
    rel_path    TEXT NOT NULL,
    parent_path TEXT NOT NULL DEFAULT '',
    name        TEXT NOT NULL,
    video_count INTEGER NOT NULL DEFAULT 0,
    subdir_count INTEGER NOT NULL DEFAULT 0,
    deep_count  INTEGER NOT NULL DEFAULT 0,
    scan_token  INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (root_id, rel_path)
);
"#;

const ARCHIVE_SCHEMA: &str = r#"
CREATE TABLE IF NOT EXISTS ebook_archives (
    id             TEXT PRIMARY KEY,
    root_id        INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
    group_id       TEXT NOT NULL,
    shard_index    INTEGER NOT NULL,
    shard_total    INTEGER NOT NULL,
    file_path      TEXT NOT NULL,
    file_name      TEXT NOT NULL,
    book_count     INTEGER NOT NULL DEFAULT 0,
    readable_books INTEGER NOT NULL DEFAULT 0,
    size_bytes     INTEGER NOT NULL DEFAULT 0,
    sha256         TEXT NOT NULL,
    built_at       INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ebook_archives_root ON ebook_archives(root_id);
"#;

pub struct Db {
    conn: Mutex<Connection>,
}

impl Db {
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)
                .with_context(|| format!("create database directory {}", parent.display()))?;
        }
        let conn =
            Connection::open(path).with_context(|| format!("open database {}", path.display()))?;
        conn.execute_batch(
            "PRAGMA journal_mode=WAL;
             PRAGMA synchronous=NORMAL;
             PRAGMA foreign_keys=ON;
             PRAGMA busy_timeout=5000;
             PRAGMA temp_store=MEMORY;
             PRAGMA cache_size=-16000;",
        )?;
        migrate(&conn)?;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS player_resources (
                kind TEXT NOT NULL,
                lang TEXT NOT NULL,
                identity TEXT NOT NULL,
                entry TEXT NOT NULL,
                PRIMARY KEY(kind, lang, identity)
            );"
        )?;
        Ok(Self {
            conn: Mutex::new(conn),
        })
    }

    pub fn lock(&self) -> MutexGuard<'_, Connection> {
        match self.conn.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        }
    }
}

fn migrate(conn: &Connection) -> Result<()> {
    let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version < 1 {
        conn.execute_batch(SCHEMA)?;
        conn.pragma_update(None, "user_version", 1)?;
    }
    let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version < 3 {
        let has_fast: bool = conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('roots') WHERE name = 'fast_scan')",
            [],
            |row| row.get(0),
        )?;
        if !has_fast {
            let has_legacy: bool = conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM pragma_table_info('roots') WHERE name = 'random_pick')",
                [],
                |row| row.get(0),
            )?;
            conn.execute_batch(
                "ALTER TABLE roots ADD COLUMN fast_scan INTEGER NOT NULL DEFAULT 0",
            )?;
            if has_legacy {
                conn.execute_batch("UPDATE roots SET fast_scan = random_pick")?;
            }
        }
        conn.pragma_update(None, "user_version", 3)?;
    }
    let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version < 4 {
        let has_column: bool = conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('books') WHERE name = 'meta_scanned')",
            [],
            |row| row.get(0),
        )?;
        if !has_column {
            conn.execute_batch(
                "ALTER TABLE books ADD COLUMN meta_scanned INTEGER NOT NULL DEFAULT 1",
            )?;
        }
        conn.pragma_update(None, "user_version", 4)?;
    }
    let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version < 5 {
        // `roots.path` used to be globally unique and `kind` was limited to the
        // three media kinds. The same folder is allowed to be shared both as a
        // music root and as a video root, so the constraint becomes
        // `(path, kind)`. SQLite cannot drop a column constraint in place, so
        // the table is rebuilt while foreign keys are disabled (otherwise
        // DROP TABLE would cascade into tracks/books/audiobooks).
        let roots_sql: Option<String> = conn
            .query_row(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'roots'",
                [],
                |row| row.get(0),
            )
            .optional()?;
        let needs_rebuild = roots_sql
            .as_deref()
            .map(|sql| !sql.contains("'video'"))
            .unwrap_or(false);
        if needs_rebuild {
            conn.pragma_update(None, "foreign_keys", false)?;
            let rebuilt = conn.execute_batch(
                "CREATE TABLE roots_migrated (
                     id           INTEGER PRIMARY KEY AUTOINCREMENT,
                     path         TEXT NOT NULL,
                     kind         TEXT NOT NULL CHECK (kind IN ('music','audiobook','book','video')),
                     music_mode   TEXT,
                     fast_scan    INTEGER NOT NULL DEFAULT 0,
                     display_name TEXT NOT NULL,
                     created_at   INTEGER NOT NULL,
                     last_scan_at INTEGER,
                     scan_token   INTEGER NOT NULL DEFAULT 0,
                     item_count   INTEGER NOT NULL DEFAULT 0,
                     scan_state   TEXT NOT NULL DEFAULT 'idle',
                     UNIQUE (path, kind)
                 );
                 INSERT INTO roots_migrated (id, path, kind, music_mode, fast_scan, display_name,
                                             created_at, last_scan_at, scan_token, item_count, scan_state)
                     SELECT id, path, kind, music_mode, fast_scan, display_name,
                            created_at, last_scan_at, scan_token, item_count, scan_state
                     FROM roots;
                 DROP TABLE roots;
                 ALTER TABLE roots_migrated RENAME TO roots;",
            );
            conn.pragma_update(None, "foreign_keys", true)?;
            rebuilt?;
        }
        conn.execute_batch(VIDEO_SCHEMA)?;
        conn.pragma_update(None, "user_version", 5)?;
    }
    let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version < 6 {
        let tracks_has_start: bool = conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('tracks') WHERE name = 'start_ms')",
            [],
            |row| row.get(0),
        )?;
        let chapters_has_start: bool = conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('audiobook_chapters') WHERE name = 'start_ms')",
            [],
            |row| row.get(0),
        )?;
        if !tracks_has_start || !chapters_has_start {
            conn.pragma_update(None, "foreign_keys", false)?;
            let res: Result<()> = (|| {
                if !tracks_has_start {
                    conn.execute_batch(
                        "CREATE TABLE tracks_migrated (
                             id           INTEGER PRIMARY KEY AUTOINCREMENT,
                             root_id      INTEGER NOT NULL REFERENCES roots(id) ON DELETE CASCADE,
                             path         TEXT NOT NULL,
                             rel_path     TEXT NOT NULL,
                             file_name    TEXT NOT NULL,
                             title        TEXT NOT NULL,
                             artist       TEXT NOT NULL DEFAULT '',
                             album        TEXT NOT NULL DEFAULT '',
                             album_artist TEXT NOT NULL DEFAULT '',
                             genre        TEXT NOT NULL DEFAULT '',
                             year         INTEGER NOT NULL DEFAULT 0,
                             duration_sec INTEGER NOT NULL DEFAULT 0,
                             track_no     INTEGER NOT NULL DEFAULT 0,
                             disc_no      INTEGER NOT NULL DEFAULT 0,
                             size         INTEGER NOT NULL DEFAULT 0,
                             mtime        INTEGER NOT NULL DEFAULT 0,
                             from_video   INTEGER NOT NULL DEFAULT 0,
                             has_art      INTEGER NOT NULL DEFAULT 0,
                             art_key      TEXT,
                             sort_path    TEXT NOT NULL DEFAULT '',
                             scan_token   INTEGER NOT NULL DEFAULT 0,
                             start_ms     INTEGER NOT NULL DEFAULT 0,
                             end_ms       INTEGER NOT NULL DEFAULT 0,
                             media_id     TEXT NOT NULL DEFAULT '',
                             cue_path     TEXT NOT NULL DEFAULT '',
                             cue_mtime    INTEGER NOT NULL DEFAULT 0,
                             UNIQUE (root_id, path, start_ms)
                         );
                         INSERT INTO tracks_migrated (
                             id, root_id, path, rel_path, file_name, title, artist, album,
                             album_artist, genre, year, duration_sec, track_no, disc_no,
                             size, mtime, from_video, has_art, art_key, sort_path, scan_token
                         )
                         SELECT id, root_id, path, rel_path, file_name, title, artist, album,
                                album_artist, genre, year, duration_sec, track_no, disc_no,
                                size, mtime, from_video, has_art, art_key, sort_path, scan_token
                         FROM tracks;
                         DROP TABLE tracks;
                         ALTER TABLE tracks_migrated RENAME TO tracks;
                         CREATE INDEX IF NOT EXISTS idx_tracks_root ON tracks(root_id);
                         CREATE INDEX IF NOT EXISTS idx_tracks_artist ON tracks(artist COLLATE NOCASE, album COLLATE NOCASE);
                         CREATE INDEX IF NOT EXISTS idx_tracks_album ON tracks(album COLLATE NOCASE);
                         CREATE INDEX IF NOT EXISTS idx_tracks_scan ON tracks(root_id, scan_token);
                         CREATE INDEX IF NOT EXISTS idx_tracks_media_id ON tracks(media_id);
                         UPDATE tracks SET mtime = 0
                         WHERE lower(path) LIKE '%.m4a'
                            OR lower(path) LIKE '%.m4b'
                            OR lower(path) LIKE '%.mp4'
                            OR lower(path) LIKE '%.flac'
                            OR lower(path) LIKE '%.ogg'
                            OR lower(path) LIKE '%.oga'
                            OR lower(path) LIKE '%.opus';",
                    )?;
                }
                if !chapters_has_start {
                    conn.execute_batch(
                        "CREATE TABLE audiobook_chapters_migrated (
                             id           INTEGER PRIMARY KEY AUTOINCREMENT,
                             book_id      TEXT NOT NULL REFERENCES audiobooks(id) ON DELETE CASCADE,
                             path         TEXT NOT NULL,
                             rel_path     TEXT NOT NULL,
                             file_name    TEXT NOT NULL,
                             title        TEXT NOT NULL,
                             track_no     INTEGER NOT NULL DEFAULT 0,
                             duration_sec INTEGER NOT NULL DEFAULT 0,
                             size         INTEGER NOT NULL DEFAULT 0,
                             mtime        INTEGER NOT NULL DEFAULT 0,
                             from_video   INTEGER NOT NULL DEFAULT 0,
                             scan_token   INTEGER NOT NULL DEFAULT 0,
                             start_ms     INTEGER NOT NULL DEFAULT 0,
                             end_ms       INTEGER NOT NULL DEFAULT 0,
                             cue_path     TEXT NOT NULL DEFAULT '',
                             cue_mtime    INTEGER NOT NULL DEFAULT 0,
                             UNIQUE (path, start_ms)
                         );
                         INSERT INTO audiobook_chapters_migrated (
                             id, book_id, path, rel_path, file_name, title, track_no,
                             duration_sec, size, mtime, from_video, scan_token
                         )
                         SELECT id, book_id, path, rel_path, file_name, title, track_no,
                                duration_sec, size, mtime, from_video, scan_token
                         FROM audiobook_chapters;
                         DROP TABLE audiobook_chapters;
                         ALTER TABLE audiobook_chapters_migrated RENAME TO audiobook_chapters;
                         CREATE INDEX IF NOT EXISTS idx_chapters_book ON audiobook_chapters(book_id);
                         CREATE INDEX IF NOT EXISTS idx_chapters_path ON audiobook_chapters(path);",
                    )?;
                }
                Ok(())
            })();
            conn.pragma_update(None, "foreign_keys", true)?;
            res?;
        }
        conn.pragma_update(None, "user_version", 6)?;
    }
    let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version < 7 {
        conn.execute_batch(ARCHIVE_SCHEMA)?;
        conn.pragma_update(None, "user_version", 7)?;
    }
    let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version < 8 {
        // Keep the paginated books tab fast on existing databases.
        conn.execute_batch(
            "CREATE INDEX IF NOT EXISTS idx_books_title
                 ON books(title COLLATE NOCASE, rel_path COLLATE NOCASE);
             CREATE INDEX IF NOT EXISTS idx_books_root_title
                 ON books(root_id, title COLLATE NOCASE, rel_path COLLATE NOCASE);",
        )?;
        conn.pragma_update(None, "user_version", 8)?;
    }
    if version < 9 {
        let tx = conn.unchecked_transaction()?;
        let has_column: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('tracks') WHERE name = 'added_at')",
            [],
            |row| row.get(0),
        )?;
        if !has_column {
            tx.execute_batch(
                "ALTER TABLE tracks ADD COLUMN added_at INTEGER NOT NULL DEFAULT 0;
                 UPDATE tracks SET added_at = COALESCE((SELECT created_at FROM roots WHERE id = tracks.root_id), 0);",
            )?;
        }
        tx.pragma_update(None, "user_version", 9)?;
        tx.commit()?;
    }
    Ok(())
}

// ---------------------------------------------------------------- meta helpers

pub fn meta_get(conn: &Connection, key: &str) -> Result<Option<String>> {
    Ok(conn
        .query_row(
            "SELECT value FROM meta WHERE key = ?1",
            params![key],
            |row| row.get(0),
        )
        .optional()?)
}

pub fn meta_set(conn: &Connection, key: &str, value: &str) -> Result<()> {
    conn.execute(
        "INSERT INTO meta(key, value) VALUES (?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        params![key, value],
    )?;
    Ok(())
}

pub fn meta_delete(conn: &Connection, key: &str) -> Result<()> {
    conn.execute("DELETE FROM meta WHERE key = ?1", params![key])?;
    Ok(())
}

fn default_device_name(device_id: &str) -> String {
    let host = std::env::var("HOSTNAME")
        .or_else(|_| std::env::var("COMPUTERNAME"))
        .unwrap_or_else(|_| "Aurora Desktop".to_string());
    let host = host
        .split('.')
        .next()
        .unwrap_or("Aurora Desktop")
        .to_string();
    let suffix: String = device_id.chars().take(4).collect::<String>().to_uppercase();
    format!("{host} · {suffix}")
}

/// Loads (or creates) the persistent device identity.
pub fn ensure_identity(conn: &Connection) -> Result<(String, String)> {
    let device_id = match meta_get(conn, "device_id")? {
        Some(id) if !id.trim().is_empty() => id,
        _ => {
            let id = uuid::Uuid::new_v4().to_string();
            meta_set(conn, "device_id", &id)?;
            id
        }
    };
    let device_name = match meta_get(conn, "device_name")? {
        Some(name) if !name.trim().is_empty() => name,
        _ => {
            let name = default_device_name(&device_id);
            meta_set(conn, "device_name", &name)?;
            name
        }
    };
    Ok((device_id, device_name))
}

// ------------------------------------------------------------- library version

fn feed_str(hasher: &mut u64, value: &str) {
    const FNV_PRIME: u64 = 1099511628211;
    for byte in value.as_bytes() {
        *hasher ^= *byte as u64;
        *hasher = hasher.wrapping_mul(FNV_PRIME);
    }
    *hasher ^= 0xff;
    *hasher = hasher.wrapping_mul(FNV_PRIME);
}

fn feed_i64(hasher: &mut u64, value: i64) {
    feed_str(hasher, &value.to_string());
}

fn content_signature(conn: &Connection) -> Result<String> {
    let mut hasher: u64 = 1469598103934665603;

    let mut stmt = conn.prepare(
        "SELECT id, path, kind, COALESCE(music_mode,''), display_name, fast_scan FROM roots ORDER BY id",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        feed_i64(&mut hasher, row.get(0)?);
        feed_str(&mut hasher, &row.get::<_, String>(1)?);
        feed_str(&mut hasher, &row.get::<_, String>(2)?);
        feed_str(&mut hasher, &row.get::<_, String>(3)?);
        feed_str(&mut hasher, &row.get::<_, String>(4)?);
        feed_i64(&mut hasher, row.get(5)?);
    }
    drop(rows);
    drop(stmt);

    let mut stmt = conn.prepare(
        "SELECT id, title, artist, album, path, duration_sec, track_no, disc_no,
                from_video, has_art, size, mtime, start_ms, end_ms, media_id, COALESCE(art_key, ''),
                genre, year, added_at
         FROM tracks ORDER BY id",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        feed_i64(&mut hasher, row.get(0)?);
        feed_str(&mut hasher, &row.get::<_, String>(1)?);
        feed_str(&mut hasher, &row.get::<_, String>(2)?);
        feed_str(&mut hasher, &row.get::<_, String>(3)?);
        feed_str(&mut hasher, &row.get::<_, String>(4)?);
        feed_i64(&mut hasher, row.get(5)?);
        feed_i64(&mut hasher, row.get(6)?);
        feed_i64(&mut hasher, row.get(7)?);
        feed_i64(&mut hasher, row.get(8)?);
        feed_i64(&mut hasher, row.get(9)?);
        feed_i64(&mut hasher, row.get(10)?);
        feed_i64(&mut hasher, row.get(11)?);
        feed_i64(&mut hasher, row.get(12)?);
        feed_i64(&mut hasher, row.get(13)?);
        feed_str(&mut hasher, &row.get::<_, String>(14)?);
        feed_str(&mut hasher, &row.get::<_, String>(15)?);
        feed_str(&mut hasher, &row.get::<_, String>(16)?);
        feed_i64(&mut hasher, row.get(17)?);
        feed_i64(&mut hasher, row.get(18)?);
    }
    drop(rows);
    drop(stmt);

    let mut stmt = conn.prepare(
        "SELECT path, title, author, size, format, has_cover, meta_scanned
         FROM books ORDER BY path",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        feed_str(&mut hasher, &row.get::<_, String>(0)?);
        feed_str(&mut hasher, &row.get::<_, String>(1)?);
        feed_str(&mut hasher, &row.get::<_, String>(2)?);
        feed_i64(&mut hasher, row.get(3)?);
        feed_str(&mut hasher, &row.get::<_, String>(4)?);
        feed_i64(&mut hasher, row.get(5)?);
        feed_i64(&mut hasher, row.get(6)?);
    }
    drop(rows);
    drop(stmt);

    let mut stmt = conn.prepare(
        "SELECT b.id, b.title, c.path, c.title, c.track_no, c.duration_sec, c.size,
                c.start_ms, c.end_ms
         FROM audiobooks b LEFT JOIN audiobook_chapters c ON c.book_id = b.id
         ORDER BY b.id, c.path, c.start_ms",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        feed_str(&mut hasher, &row.get::<_, String>(0)?);
        feed_str(&mut hasher, &row.get::<_, String>(1)?);
        feed_str(
            &mut hasher,
            &row.get::<_, Option<String>>(2)?.unwrap_or_default(),
        );
        feed_str(
            &mut hasher,
            &row.get::<_, Option<String>>(3)?.unwrap_or_default(),
        );
        feed_i64(&mut hasher, row.get::<_, Option<i64>>(4)?.unwrap_or(0));
        feed_i64(&mut hasher, row.get::<_, Option<i64>>(5)?.unwrap_or(0));
        feed_i64(&mut hasher, row.get::<_, Option<i64>>(6)?.unwrap_or(0));
        feed_i64(&mut hasher, row.get::<_, Option<i64>>(7)?.unwrap_or(0));
        feed_i64(&mut hasher, row.get::<_, Option<i64>>(8)?.unwrap_or(0));
    }
    drop(rows);
    drop(stmt);

    // Video files are not part of `/library/all`, but the relay index maps each
    // file id to its owning root, so every path change has to bump the version:
    // otherwise a renamed video keeps the old index and playback 403s until the
    // next unrelated change. Hashing path/size/mtime is cheap next to a scan and
    // keeps the list root counts implicitly covered.
    let mut stmt = conn.prepare("SELECT path, root_id, size, mtime FROM videos ORDER BY path")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        feed_str(&mut hasher, &row.get::<_, String>(0)?);
        feed_i64(&mut hasher, row.get(1)?);
        feed_i64(&mut hasher, row.get(2)?);
        feed_i64(&mut hasher, row.get(3)?);
    }
    drop(rows);
    drop(stmt);

    let mut stmt =
        conn.prepare("SELECT id, sha256, built_at FROM ebook_archives ORDER BY id")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        feed_str(&mut hasher, &row.get::<_, String>(0)?);
        feed_str(&mut hasher, &row.get::<_, String>(1)?);
        feed_i64(&mut hasher, row.get(2)?);
    }

    Ok(format!("{hasher:016x}"))
}

/// Updates the library version only when the content actually changed, keeping
/// the value stable across restarts (remote_database.md §4.1).
///
/// This hashes every indexed row, so it is only worth its cost where the whole
/// library is about to be compared anyway: at startup, and as the fallback in
/// [`library_version`]. Callers that already know the library changed use
/// [`bump_library_version`] instead.
pub fn refresh_library_version(conn: &Connection) -> Result<i64> {
    let signature = content_signature(conn)?;
    let previous_signature = meta_get(conn, "library_signature")?;
    let previous_version: i64 = meta_get(conn, "library_version")?
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);

    if previous_version > 0 {
        if previous_signature.as_deref() == Some(signature.as_str()) {
            return Ok(previous_version);
        }
        if previous_signature.is_none() {
            // [`bump_library_version`] already moved the version and dropped the
            // signature; re-anchoring it keeps the value stable from here on.
            meta_set(conn, "library_signature", &signature)?;
            return Ok(previous_version);
        }
    }

    let version = next_version(previous_version);
    meta_set(conn, "library_signature", &signature)?;
    meta_set(conn, "library_version", &version.to_string())?;
    Ok(version)
}

/// Cheap version bump for callers that already know the library changed
/// (root added/renamed/removed, a scan wrote rows).
///
/// It never walks the tables, so it stays O(1) no matter how big the library
/// is. The stored content signature is dropped to mark it stale: the next
/// [`refresh_library_version`] (startup) recomputes it without bumping again.
pub fn bump_library_version(conn: &Connection) -> Result<i64> {
    let previous_version: i64 = meta_get(conn, "library_version")?
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let version = next_version(previous_version);
    meta_set(conn, "library_version", &version.to_string())?;
    meta_delete(conn, "library_signature")?;
    Ok(version)
}

/// Monotonic, wall-clock seeded so clients also see a fresh value after a
/// restart that only re-bumped an already high version.
fn next_version(previous_version: i64) -> i64 {
    let now = now_ms();
    if now > previous_version {
        now
    } else {
        previous_version + 1
    }
}

pub fn library_version(conn: &Connection) -> Result<i64> {
    if let Some(value) = meta_get(conn, "library_version")?.and_then(|v| v.parse::<i64>().ok()) {
        if value > 0 {
            return Ok(value);
        }
    }
    refresh_library_version(conn)
}

// --------------------------------------------------------------------- roots

fn row_to_root(row: &rusqlite::Row<'_>) -> rusqlite::Result<RootInfo> {
    Ok(RootInfo {
        id: row.get(0)?,
        path: row.get(1)?,
        kind: row.get(2)?,
        music_mode: row.get(3)?,
        fast_scan: row.get::<_, i64>(4)? != 0,
        display_name: row.get(5)?,
        created_at: row.get(6)?,
        last_scan_at: row.get(7)?,
        scan_state: row.get(8)?,
        item_count: row.get(9)?,
    })
}

const ROOT_COLUMNS: &str =
    "id, path, kind, music_mode, fast_scan, display_name, created_at, last_scan_at, scan_state, item_count";

pub fn list_roots(conn: &Connection) -> Result<Vec<RootInfo>> {
    let mut stmt = conn.prepare(&format!(
        "SELECT {ROOT_COLUMNS} FROM roots ORDER BY created_at ASC, id ASC"
    ))?;
    let rows = stmt.query_map([], row_to_root)?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

pub fn get_root(conn: &Connection, id: i64) -> Result<RootInfo> {
    conn.query_row(
        &format!("SELECT {ROOT_COLUMNS} FROM roots WHERE id = ?1"),
        params![id],
        row_to_root,
    )
    .optional()?
    .ok_or_else(|| anyhow!("共享目录不存在 (id={id})"))
}

pub fn add_root(
    conn: &Connection,
    path: &str,
    kind: &str,
    music_mode: Option<&str>,
    display_name: Option<&str>,
    fast_scan: bool,
) -> Result<RootInfo> {
    if !matches!(
        kind,
        KIND_MUSIC | KIND_AUDIOBOOK | KIND_BOOK | KIND_VIDEO
    ) {
        return Err(anyhow!("未知的目录类型: {kind}"));
    }
    let mode = if kind == KIND_MUSIC {
        Some(match music_mode.unwrap_or(MODE_TAG) {
            MODE_FOLDER => MODE_FOLDER,
            _ => MODE_TAG,
        })
    } else {
        None
    };

    let raw = PathBuf::from(path);
    if !raw.is_dir() {
        return Err(anyhow!("目录不存在或不可访问: {path}"));
    }
    let canonical = raw
        .canonicalize()
        .with_context(|| format!("无法解析目录路径: {path}"))?;
    let canonical = canonical.to_string_lossy().to_string();

    let existing: Option<i64> = conn
        .query_row(
            "SELECT id FROM roots WHERE path = ?1 AND kind = ?2",
            params![canonical, kind],
            |row| row.get(0),
        )
        .optional()?;
    if let Some(id) = existing {
        return Err(anyhow!("该目录已经添加过了 (id={id})"));
    }

    let name = display_name
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| {
            Path::new(&canonical)
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_else(|| canonical.clone())
        });

    conn.execute(
        "INSERT INTO roots(path, kind, music_mode, fast_scan, display_name, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
        params![
            canonical,
            kind,
            mode,
            if fast_scan { 1 } else { 0 },
            name,
            now_ms()
        ],
    )?;
    let id = conn.last_insert_rowid();
    bump_library_version(conn)?;
    get_root(conn, id)
}

pub fn update_root(
    conn: &Connection,
    id: i64,
    display_name: Option<&str>,
    music_mode: Option<&str>,
    fast_scan: Option<bool>,
) -> Result<RootInfo> {
    let root = get_root(conn, id)?;
    if let Some(name) = display_name {
        let name = name.trim();
        if name.is_empty() {
            return Err(anyhow!("显示名称不能为空"));
        }
        conn.execute(
            "UPDATE roots SET display_name = ?1 WHERE id = ?2",
            params![name, id],
        )?;
    }
    if root.kind == KIND_MUSIC {
        if let Some(mode) = music_mode {
            let mode = if mode == MODE_FOLDER {
                MODE_FOLDER
            } else {
                MODE_TAG
            };
            conn.execute(
                "UPDATE roots SET music_mode = ?1 WHERE id = ?2",
                params![mode, id],
            )?;
        }
    }
    if root.kind == KIND_BOOK {
        if let Some(fast_scan) = fast_scan {
            if !fast_scan && root.fast_scan {
                return Err(anyhow!("快速扫描模式启用后不能撤销"));
            }
            if fast_scan {
                conn.execute("UPDATE roots SET fast_scan = 1 WHERE id = ?1", params![id])?;
            }
        }
    }
    bump_library_version(conn)?;
    get_root(conn, id)
}

pub fn remove_root(conn: &Connection, id: i64) -> Result<()> {
    get_root(conn, id)?;
    let archive_paths: Vec<String> = {
        let mut stmt =
            conn.prepare("SELECT file_path FROM ebook_archives WHERE root_id = ?1")?;
        let mut rows = stmt.query(params![id])?;
        let mut out = Vec::new();
        while let Some(row) = rows.next()? {
            out.push(row.get(0)?);
        }
        out
    };
    let tx = conn.unchecked_transaction()?;
    tx.execute(
        "DELETE FROM art WHERE key IN (SELECT art_key FROM tracks WHERE root_id = ?1 AND art_key IS NOT NULL)",
        params![id],
    )?;
    tx.execute(
        "DELETE FROM art WHERE key LIKE ?1 OR key LIKE ?2",
        params![format!("album:{}:%", id), format!("music:{}:%", id)],
    )?;
    tx.execute(
        "DELETE FROM art WHERE key LIKE ?1",
        params![format!("audiobook:ab:{}:%", id)],
    )?;
    tx.execute(
        "DELETE FROM art WHERE key IN (SELECT 'book:' || path FROM books WHERE root_id = ?1)",
        params![id],
    )?;
    tx.execute("DELETE FROM roots WHERE id = ?1", params![id])?;
    tx.commit()?;
    for path in archive_paths {
        let _ = std::fs::remove_file(path);
    }
    bump_library_version(conn)?;
    Ok(())
}

/// Drops all indexed rows and covers owned by `root_id` before a deep rescan.
pub fn clear_root_items(conn: &Connection, root_id: i64) -> Result<()> {
    let root = get_root(conn, root_id)?;
    let tx = conn.unchecked_transaction()?;
    match root.kind.as_str() {
        KIND_MUSIC => {
            tx.execute(
                "DELETE FROM art WHERE key IN (SELECT art_key FROM tracks WHERE root_id = ?1 AND art_key IS NOT NULL)",
                params![root_id],
            )?;
            tx.execute(
                "DELETE FROM art WHERE key LIKE ?1 OR key LIKE ?2",
                params![format!("album:{}:%", root_id), format!("music:{}:%", root_id)],
            )?;
            tx.execute("DELETE FROM tracks WHERE root_id = ?1", params![root_id])?;
        }
        KIND_AUDIOBOOK => {
            tx.execute(
                "DELETE FROM art WHERE key LIKE ?1",
                params![format!("audiobook:ab:{}:%", root_id)],
            )?;
            tx.execute(
                "DELETE FROM audiobooks WHERE root_id = ?1",
                params![root_id],
            )?;
        }
        KIND_BOOK => {
            tx.execute(
                "DELETE FROM art WHERE key IN (SELECT 'book:' || path FROM books WHERE root_id = ?1)",
                params![root_id],
            )?;
            tx.execute("DELETE FROM books WHERE root_id = ?1", params![root_id])?;
        }
        KIND_VIDEO => {
            tx.execute("DELETE FROM videos WHERE root_id = ?1", params![root_id])?;
            tx.execute("DELETE FROM video_dirs WHERE root_id = ?1", params![root_id])?;
        }
        _ => {}
    }
    tx.execute(
        "UPDATE roots SET item_count = 0 WHERE id = ?1",
        params![root_id],
    )?;
    tx.commit()?;
    bump_library_version(conn)?;
    Ok(())
}

pub fn set_scan_state(conn: &Connection, id: i64, state: &str) -> Result<()> {
    conn.execute(
        "UPDATE roots SET scan_state = ?1 WHERE id = ?2",
        params![state, id],
    )?;
    Ok(())
}

pub fn finish_scan(conn: &Connection, id: i64, item_count: i64) -> Result<()> {
    conn.execute(
        "UPDATE roots SET last_scan_at = ?1, item_count = ?2, scan_state = 'idle' WHERE id = ?3",
        params![now_ms(), item_count, id],
    )?;
    Ok(())
}

// -------------------------------------------------------------------- reading

pub fn load_tracks(conn: &Connection) -> Result<(bool, Vec<TrackDto>)> {
    let path_order: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM roots WHERE kind = 'music' AND music_mode = 'folder')",
        [],
        |row| row.get(0),
    )?;

    let order = if path_order {
        "t.artist COLLATE NOCASE, t.album COLLATE NOCASE, t.path COLLATE NOCASE, t.start_ms"
    } else {
        "t.artist COLLATE NOCASE, t.album COLLATE NOCASE,
         CASE WHEN t.disc_no = 0 THEN 2147483647 ELSE t.disc_no END,
         CASE WHEN t.track_no = 0 THEN 2147483647 ELSE t.track_no END,
         t.start_ms, t.title COLLATE NOCASE, t.file_name COLLATE NOCASE"
    };

    let sql = format!(
        "SELECT t.id, t.title, t.artist, t.album, t.duration_sec, t.track_no, t.disc_no,
                t.has_art, t.path, t.file_name, t.size, t.from_video, t.root_id,
                t.start_ms, t.end_ms, t.media_id, t.art_key, t.genre, t.year, t.added_at
         FROM tracks t JOIN roots r ON r.id = t.root_id
         ORDER BY {order}"
    );

    let mut stmt = conn.prepare(&sql)?;
    let mut rows = stmt.query([])?;
    let mut out = Vec::new();
    while let Some(row) = rows.next()? {
        let id: i64 = row.get(0)?;
        let artist: String = row.get(2)?;
        let album: String = row.get(3)?;
        let artist = artist.trim().to_string();
        let album = album.trim().to_string();
        let artist_key = artist.to_lowercase();
        let album_key = album.to_lowercase();
        let media_id: String = row.get(15)?;
        let art_id = if media_id.is_empty() {
            id.to_string()
        } else {
            encode(&media_id)
        };
        out.push(TrackDto {
            id: id.to_string(),
            title: row.get(1)?,
            artist,
            album,
            album_id: format!("{artist_key}::{album_key}"),
            artist_id: artist_key,
            duration_sec: row.get(4)?,
            track_number: row.get(5)?,
            disc_number: row.get(6)?,
            has_art: row.get::<_, i64>(7)? != 0,
            art_key: row.get::<_, Option<String>>(16)?.and_then(|key| {
                key.strip_prefix("music:")
                    .and_then(|suffix| suffix.split_once(':'))
                    .map(|(_, hash)| format!("sha1:{hash}"))
            }),
            merge_titles: true,
            path: row.get(8)?,
            file_name: row.get(9)?,
            size: row.get(10)?,
            from_video: row.get::<_, i64>(11)? != 0,
            root_id: row.get(12)?,
            art_url: Some(format!("/media/songart?id={art_id}")),
            start_ms: row.get(13)?,
            end_ms: row.get(14)?,
            media_id,
            genre: row.get(17)?,
            year: row.get(18)?,
            added_at: row.get(19)?,
        });
    }
    Ok((path_order, out))
}

pub fn music_library(conn: &Connection) -> Result<MusicLibrary> {
    let (path_order, tracks) = load_tracks(conn)?;
    let total_tracks = tracks.len() as i64;
    let mut artists: Vec<ArtistGroup> = Vec::new();

    for track in tracks {
        let artist_name = if track.artist.is_empty() {
            "未知艺人".to_string()
        } else {
            track.artist.clone()
        };
        let album_title = if track.album.is_empty() {
            "未知专辑".to_string()
        } else {
            track.album.clone()
        };
        let artist_key = artist_name.to_lowercase();

        let artist_index = match artists.last() {
            Some(last) if last.id == artist_key => artists.len() - 1,
            _ => {
                artists.push(ArtistGroup {
                    id: artist_key.clone(),
                    name: artist_name.clone(),
                    track_count: 0,
                    albums: Vec::new(),
                });
                artists.len() - 1
            }
        };
        let artist = &mut artists[artist_index];
        artist.track_count += 1;

        let album_key = track.album_id.clone();
        let album_index = match artist.albums.last() {
            Some(last) if last.id == album_key => artist.albums.len() - 1,
            _ => {
                artist.albums.push(AlbumGroup {
                    id: album_key,
                    title: album_title,
                    artist: artist_name,
                    cover_track_id: None,
                    duration_sec: 0,
                    tracks: Vec::new(),
                });
                artist.albums.len() - 1
            }
        };
        let album = &mut artist.albums[album_index];
        album.duration_sec += track.duration_sec;
        if album.cover_track_id.is_none() && track.has_art {
            album.cover_track_id = Some(if track.media_id.is_empty() {
                track.id.clone()
            } else {
                track.media_id.clone()
            });
        }
        album.tracks.push(track);
    }

    Ok(MusicLibrary {
        path_order,
        total_tracks,
        artists,
    })
}

fn encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for byte in s.as_bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*byte as char)
            }
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

pub fn audiobooks(conn: &Connection) -> Result<Vec<AudiobookDto>> {
    let mut stmt = conn.prepare(
        "SELECT id, root_id, title, rel_path, duration_sec, has_art
         FROM audiobooks ORDER BY title COLLATE NOCASE, rel_path COLLATE NOCASE",
    )?;
    let mut rows = stmt.query([])?;
    let mut out = Vec::new();
    while let Some(row) = rows.next()? {
        let id: String = row.get(0)?;
        let has_art: i64 = row.get(5)?;
        out.push(AudiobookDto {
            rel_path: row.get(3)?,
            id: id.clone(),
            root_id: row.get(1)?,
            title: row.get(2)?,
            chapter_count: 0,
            duration_sec: row.get(4)?,
            has_art: has_art != 0,
            cover_url: if has_art != 0 {
                Some(format!("/media/cover?kind=audiobook&key={}", encode(&id)))
            } else {
                None
            },
            chapters: Vec::new(),
        });
    }
    drop(rows);
    drop(stmt);

    let mut ch_stmt = conn.prepare(
        "SELECT path, title, track_no, duration_sec, size, from_video, rel_path, start_ms, end_ms
         FROM audiobook_chapters WHERE book_id = ?1",
    )?;
    for book in &mut out {
        let mut ch_rows = ch_stmt.query(params![book.id])?;
        let mut list: Vec<(String, ChapterDto)> = Vec::new();
        while let Some(row) = ch_rows.next()? {
            let path: String = row.get(0)?;
            list.push((
                row.get::<_, String>(6)?,
                ChapterDto {
                    audio_url: format!("/media/audiobook?path={}", encode(&path)),
                    path,
                    title: row.get(1)?,
                    track_number: row.get(2)?,
                    duration_sec: row.get(3)?,
                    size: row.get(4)?,
                    from_video: row.get::<_, i64>(5)? != 0,
                    start_ms: row.get(7)?,
                    end_ms: row.get(8)?,
                },
            ));
        }
        list.sort_by(|a, b| {
            let (ra, ca) = a;
            let (rb, cb) = b;
            let ka = (ca.track_number == 0, ca.track_number);
            let kb = (cb.track_number == 0, cb.track_number);
            ka.cmp(&kb)
                .then_with(|| util::natural_cmp(ra, rb))
                .then_with(|| ca.start_ms.cmp(&cb.start_ms))
        });
        book.chapters = list.into_iter().map(|(_, c)| c).collect();
        book.chapter_count = book.chapters.len() as i64;
    }
    Ok(out)
}

pub fn books(conn: &Connection) -> Result<Vec<BookDto>> {
    books_with(conn, "")
}

/// Snapshot variant: fast-scan roots can hold 100k+ books and are served lazily
/// through the ebook random/search endpoints instead of `/library/all`.
pub fn books_not_fast_scan(conn: &Connection) -> Result<Vec<BookDto>> {
    books_with(
        conn,
        "WHERE NOT EXISTS (
            SELECT 1 FROM roots r
            WHERE r.id = books.root_id AND r.kind = 'book' AND r.fast_scan = 1
         )",
    )
}

fn books_with(conn: &Connection, filter: &str) -> Result<Vec<BookDto>> {
    let sql = format!(
        "SELECT path, root_id, rel_path, title, author, size, format, has_cover, meta_scanned
         FROM books {filter} ORDER BY title COLLATE NOCASE, rel_path COLLATE NOCASE"
    );
    let mut stmt = conn.prepare(&sql)?;
    let rows = stmt.query_map([], |row| {
        let path: String = row.get(0)?;
        let has_cover: i64 = row.get(7)?;
        Ok(BookDto {
            cover_url: if has_cover != 0 {
                Some(format!("/media/cover?kind=ebook&key={}", encode(&path)))
            } else {
                None
            },
            download_url: format!("/media/ebook?path={}", encode(&path)),
            path,
            root_id: row.get(1)?,
            rel_path: row.get(2)?,
            title: row.get(3)?,
            author: row.get(4)?,
            size: row.get(5)?,
            format: row.get(6)?,
            has_cover: has_cover != 0,
            meta_scanned: row.get::<_, i64>(8)? != 0,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

/// Server-side paginated book listing. Used by the desktop books tab, which
/// must stay responsive for roots holding hundreds of thousands of books.
pub fn books_page(
    conn: &Connection,
    root_id: Option<i64>,
    query: &str,
    offset: i64,
    limit: i64,
) -> Result<BookPage> {
    let offset = offset.max(0);
    let limit = limit.clamp(1, 500);

    let mut filter = String::new();
    let mut values: Vec<rusqlite::types::Value> = Vec::new();
    if let Some(root_id) = root_id {
        filter.push_str(" AND b.root_id = ?");
        values.push(rusqlite::types::Value::Integer(root_id));
    }
    let search = query.trim();
    if !search.is_empty() {
        let escaped = search
            .replace('\\', "\\\\")
            .replace('%', "\\%")
            .replace('_', "\\_");
        let like = format!("%{escaped}%");
        filter.push_str(
            " AND (b.title LIKE ? ESCAPE '\\' OR b.author LIKE ? ESCAPE '\\' \
             OR b.rel_path LIKE ? ESCAPE '\\')",
        );
        for _ in 0..3 {
            values.push(rusqlite::types::Value::Text(like.clone()));
        }
    }

    let total: i64 = conn.query_row(
        &format!("SELECT COUNT(*) FROM books b WHERE 1=1{filter}"),
        rusqlite::params_from_iter(values.iter()),
        |row| row.get(0),
    )?;

    let sql = format!(
        "SELECT b.path, b.root_id, b.rel_path, b.title, b.author, b.size, b.format,
                b.has_cover, b.meta_scanned
         FROM books b WHERE 1=1{filter}
         ORDER BY b.title COLLATE NOCASE, b.rel_path COLLATE NOCASE
         LIMIT ? OFFSET ?"
    );
    let mut page_values = values;
    page_values.push(rusqlite::types::Value::Integer(limit));
    page_values.push(rusqlite::types::Value::Integer(offset));

    let mut stmt = conn.prepare(&sql)?;
    let rows = stmt.query_map(rusqlite::params_from_iter(page_values.iter()), |row| {
        let path: String = row.get(0)?;
        let has_cover: i64 = row.get(7)?;
        Ok(BookDto {
            cover_url: if has_cover != 0 {
                Some(format!("/media/cover?kind=ebook&key={}", encode(&path)))
            } else {
                None
            },
            download_url: format!("/media/ebook?path={}", encode(&path)),
            path,
            root_id: row.get(1)?,
            rel_path: row.get(2)?,
            title: row.get(3)?,
            author: row.get(4)?,
            size: row.get(5)?,
            format: row.get(6)?,
            has_cover: has_cover != 0,
            meta_scanned: row.get::<_, i64>(8)? != 0,
        })
    })?;
    let mut items = Vec::new();
    for row in rows {
        items.push(row?);
    }
    Ok(BookPage {
        items,
        total,
        offset,
        limit,
    })
}

pub fn stats(conn: &Connection) -> Result<LibraryStats> {
    let count = |sql: &str| -> Result<i64> { Ok(conn.query_row(sql, [], |row| row.get(0))?) };
    Ok(LibraryStats {
        roots: count("SELECT COUNT(*) FROM roots")?,
        tracks: count("SELECT COUNT(*) FROM tracks")?,
        audiobooks: count("SELECT COUNT(*) FROM audiobooks")?,
        chapters: count("SELECT COUNT(*) FROM audiobook_chapters")?,
        books: count("SELECT COUNT(*) FROM books")?,
        videos: count("SELECT COUNT(*) FROM videos")?,
        video_tracks: count("SELECT COUNT(*) FROM tracks WHERE from_video = 1")?,
        library_version: library_version(conn)?,
    })
}

// -------------------------------------------------------------- wire snapshot

pub fn wire_snapshot(
    conn: &Connection,
    device_id: &str,
    device_name: &str,
) -> Result<WireSnapshot> {
    let (path_order, tracks) = load_tracks(conn)?;
    let music = tracks
        .into_iter()
        .map(|t| WireTrack {
            id: t.id,
            title: t.title,
            artist: t.artist,
            album: t.album,
            album_id: t.album_id,
            artist_id: t.artist_id,
            duration_sec: t.duration_sec,
            track_number: t.track_number,
            disc_number: t.disc_number,
            has_art: t.has_art,
            art_key: t.art_key,
            merge_titles: t.merge_titles,
            path: t.path,
            root_key: t.root_id.to_string(),
            start_ms: t.start_ms,
            end_ms: t.end_ms,
            media_id: t.media_id,
            genre: t.genre,
            year: t.year,
            added_at: t.added_at,
        })
        .collect();

    let mut ebook_roots = Vec::new();
    let archives_by_root = {
        let all = list_archives(conn, None)?;
        let mut map: std::collections::HashMap<i64, Vec<WireEbookArchive>> =
            std::collections::HashMap::new();
        for a in all {
            if Path::new(&a.file_path).is_file() {
                map.entry(a.root_id).or_default().push(WireEbookArchive {
                    id: a.id,
                    group_id: a.group_id,
                    shard_index: a.shard_index,
                    shard_total: a.shard_total,
                    file_name: a.file_name,
                    book_count: a.book_count,
                    readable_books: a.readable_books,
                    size_bytes: a.size_bytes,
                    sha256: a.sha256,
                    built_at: a.built_at,
                });
            }
        }
        map
    };
    {
        let mut stmt = conn.prepare(
            "SELECT r.id, r.path, r.display_name,
                    (SELECT COUNT(*) FROM books b WHERE b.root_id = r.id), r.fast_scan
             FROM roots r WHERE r.kind = 'book' ORDER BY r.created_at ASC, r.id ASC",
        )?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            let id: i64 = row.get(0)?;
            ebook_roots.push(WireEbookRoot {
                key: id.to_string(),
                root_path: row.get(1)?,
                display_name: row.get(2)?,
                shelf: false,
                book_count: row.get(3)?,
                fast_scan: row.get::<_, i64>(4)? != 0,
                archives: archives_by_root.get(&id).cloned().unwrap_or_default(),
            });
        }
    }

    let ebooks = books_not_fast_scan(conn)?
        .into_iter()
        .map(|b| WireEbook {
            path: b.path,
            title: b.title,
            author: b.author,
            size: b.size,
            has_cover: b.has_cover,
            meta_scanned: b.meta_scanned,
            root_key: b.root_id.to_string(),
        })
        .collect();

    let audiobooks = audiobooks(conn)?
        .into_iter()
        .map(|b| WireAudiobook {
            id: b.id,
            title: b.title,
            has_cover: b.has_art,
            chapters: b
                .chapters
                .into_iter()
                .map(|c| WireChapter {
                    path: c.path,
                    title: c.title,
                    track_number: c.track_number,
                    duration_sec: c.duration_sec,
                    size: c.size,
                    start_ms: c.start_ms,
                    end_ms: c.end_ms,
                })
                .collect(),
            root_key: b.root_id.to_string(),
        })
        .collect();

    Ok(WireSnapshot {
        device_id: device_id.to_string(),
        device_name: device_name.to_string(),
        generated_at: now_ms(),
        library_updated_at: library_version(conn)?,
        music_path_order: path_order,
        music,
        ebook_roots,
        ebooks,
        audiobooks,
        video_roots: video_roots(conn)?,
    })
}

/// Compact file-id index for the relay agent.
///
/// Unlike [`wire_snapshot`], this includes books from fast-scan roots. Those
/// roots are deliberately left out of `/library/all` (they can hold 100k+
/// books), but the relay still has to map their `/media/ebook?path=…` file ids
/// back to a root so folder ACLs can authorize downloads.
/// Metadata used when a cached ebook is listed without the NAS online.
pub fn book_meta(conn: &Connection, path: &str) -> Result<Option<(String, String, bool)>> {
    let row = conn
        .query_row(
            "SELECT title, author, has_cover FROM books WHERE path = ?1",
            params![path],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i64>(2)? != 0,
                ))
            },
        )
        .optional()?;
    Ok(row)
}

pub fn wire_index(conn: &Connection) -> Result<serde_json::Value> {
    let mut music_stmt = conn.prepare(
        "SELECT DISTINCT COALESCE(NULLIF(media_id, ''), CAST(id AS TEXT)), root_id FROM tracks",
    )?;
    let music: Vec<serde_json::Value> = music_stmt
        .query_map([], |row| {
            let media_key: String = row.get(0)?;
            Ok(serde_json::json!({
                "id": media_key,
                "mediaId": media_key,
                "rootKey": row.get::<_, i64>(1)?.to_string(),
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;

    let mut ebook_stmt = conn.prepare("SELECT path, root_id FROM books")?;
    let ebooks: Vec<serde_json::Value> = ebook_stmt
        .query_map([], |row| {
            Ok(serde_json::json!({
                "path": row.get::<_, String>(0)?,
                "rootKey": row.get::<_, i64>(1)?.to_string(),
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;

    let mut audiobook_stmt = conn.prepare(
        "SELECT DISTINCT a.id, a.root_id, c.path
         FROM audiobooks a
         LEFT JOIN audiobook_chapters c ON c.book_id = a.id
         ORDER BY a.id, c.path",
    )?;
    let mut audiobooks: Vec<serde_json::Value> = Vec::new();
    let mut current_id = String::new();
    let mut current_root = String::new();
    let mut current_chapters: Vec<serde_json::Value> = Vec::new();
    let mut rows = audiobook_stmt.query([])?;
    while let Some(row) = rows.next()? {
        let id: String = row.get(0)?;
        if id != current_id {
            if !current_id.is_empty() {
                audiobooks.push(serde_json::json!({
                    "id": current_id,
                    "rootKey": current_root,
                    "chapters": current_chapters,
                }));
            }
            current_id = id;
            current_root = row.get::<_, i64>(1)?.to_string();
            current_chapters = Vec::new();
        }
        if let Some(path) = row.get::<_, Option<String>>(2)? {
            current_chapters.push(serde_json::json!({ "path": path }));
        }
    }
    if !current_id.is_empty() {
        audiobooks.push(serde_json::json!({
            "id": current_id,
            "rootKey": current_root,
            "chapters": current_chapters,
        }));
    }

    // Video file ids are `file_id("video", path)`, so the relay only needs the
    // path and its owning root to enforce folder grants.
    let mut video_stmt = conn.prepare("SELECT path, root_id FROM videos")?;
    let videos: Vec<serde_json::Value> = video_stmt
        .query_map([], |row| {
            Ok(serde_json::json!({
                "path": row.get::<_, String>(0)?,
                "rootKey": row.get::<_, i64>(1)?.to_string(),
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;

    Ok(serde_json::json!({
        "music": music,
        "ebooks": ebooks,
        "audiobooks": audiobooks,
        "videos": videos,
    }))
}

// -------------------------------------------------------------------- videos

/// Video roots as they travel in `/library/all`: one small entry per root.
pub fn video_roots(conn: &Connection) -> Result<Vec<WireVideoRoot>> {
    let mut stmt = conn.prepare(
        "SELECT r.id, r.path, r.display_name,
                (SELECT COUNT(*) FROM videos v WHERE v.root_id = r.id)
         FROM roots r WHERE r.kind = 'video' ORDER BY r.created_at ASC, r.id ASC",
    )?;
    let rows = stmt.query_map([], |row| {
        Ok(WireVideoRoot {
            key: row.get::<_, i64>(0)?.to_string(),
            root_path: row.get(1)?,
            display_name: row.get(2)?,
            video_count: row.get(3)?,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

fn wire_video_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<WireVideo> {
    Ok(WireVideo {
        path: row.get(0)?,
        rel_path: row.get(1)?,
        dir_path: row.get(2)?,
        name: row.get(3)?,
        title: row.get(4)?,
        size: row.get(5)?,
        mtime: row.get(6)?,
    })
}

const VIDEO_COLUMNS: &str = "path, rel_path, dir_path, file_name, title, size, mtime";

/// One file-explorer page of a video root. `dir_path` is relative to the root
/// (`""` means the root itself).
pub fn video_listing(conn: &Connection, root_key: &str, dir_path: &str) -> Result<WireVideoListing> {
    let Ok(root_id) = root_key.parse::<i64>() else {
        return Ok(WireVideoListing {
            path: dir_path.to_string(),
            dirs: Vec::new(),
            videos: Vec::new(),
        });
    };
    let dir = dir_path.trim_matches('/');

    let mut stmt = conn.prepare(
        "SELECT rel_path, name, video_count, subdir_count, deep_count
         FROM video_dirs WHERE root_id = ?1 AND parent_path = ?2
         ORDER BY name COLLATE NOCASE",
    )?;
    let rows = stmt.query_map(params![root_id, dir], |row| {
        Ok(WireVideoDir {
            path: row.get(0)?,
            name: row.get(1)?,
            video_count: row.get(2)?,
            subdir_count: row.get(3)?,
            deep_count: row.get(4)?,
        })
    })?;
    let mut dirs = Vec::new();
    for row in rows {
        dirs.push(row?);
    }

    let mut stmt = conn.prepare(&format!(
        "SELECT {VIDEO_COLUMNS} FROM videos
         WHERE root_id = ?1 AND dir_path = ?2
         ORDER BY file_name COLLATE NOCASE"
    ))?;
    let rows = stmt.query_map(params![root_id, dir], wire_video_row)?;
    let mut videos = Vec::new();
    for row in rows {
        videos.push(row?);
    }

    Ok(WireVideoListing {
        path: dir.to_string(),
        dirs,
        videos,
    })
}

/// Random videos for one folder, subfolders included. The client starts each
/// clip at a random position, so only the file order is randomized here.
pub fn video_random(
    conn: &Connection,
    root_key: &str,
    dir_path: &str,
    count: usize,
) -> Result<Vec<WireVideo>> {
    let Ok(root_id) = root_key.parse::<i64>() else {
        return Ok(Vec::new());
    };
    let dir = dir_path.trim_matches('/');
    let escaped = dir
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    let nested = format!("{escaped}/%");
    let mut stmt = conn.prepare(&format!(
        "SELECT {VIDEO_COLUMNS} FROM videos
         WHERE root_id = ?1 AND (?2 = '' OR dir_path = ?2 OR dir_path LIKE ?3 ESCAPE '\\')
         ORDER BY RANDOM() LIMIT ?4"
    ))?;
    let rows = stmt.query_map(
        params![root_id, dir, nested, count.min(200) as i64],
        wire_video_row,
    )?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

/// Root that owns one video path. Relay live/media requests use this to check
/// the device's folder grant.
pub fn video_root_id(conn: &Connection, path: &str) -> Result<Option<i64>> {
    conn.query_row(
        "SELECT root_id FROM videos WHERE path = ?1",
        params![path],
        |row| row.get(0),
    )
    .optional()
    .map_err(Into::into)
}

pub fn video_source(conn: &Connection, path: &str) -> Result<Option<PathBuf>> {
    let row: Option<String> = conn
        .query_row(
            "SELECT path FROM videos WHERE path = ?1",
            params![path],
            |row| row.get(0),
        )
        .optional()?;
    Ok(row.map(PathBuf::from))
}

// ------------------------------------------------------------- media lookups

#[derive(Debug, Clone)]
pub struct MediaSource {
    pub path: PathBuf,
    pub from_video: bool,
}

pub fn track_source(conn: &Connection, id: &str) -> Result<Option<MediaSource>> {
    let row: Option<(String, i64)> = if id.starts_with("f:") {
        conn.query_row(
            "SELECT path, from_video FROM tracks WHERE media_id = ?1 LIMIT 1",
            params![id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?
    } else {
        let Ok(numeric) = id.parse::<i64>() else {
            return Ok(None);
        };
        conn.query_row(
            "SELECT path, from_video FROM tracks WHERE id = ?1",
            params![numeric],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?
    };
    Ok(row.map(|(path, from_video)| MediaSource {
        path: PathBuf::from(path),
        from_video: from_video != 0,
    }))
}

pub fn chapter_source(conn: &Connection, path: &str) -> Result<Option<MediaSource>> {
    let row: Option<(String, i64)> = conn
        .query_row(
            "SELECT path, from_video FROM audiobook_chapters WHERE path = ?1 LIMIT 1",
            params![path],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?;
    Ok(row.map(|(path, from_video)| MediaSource {
        path: PathBuf::from(path),
        from_video: from_video != 0,
    }))
}

pub fn book_source(conn: &Connection, path: &str) -> Result<Option<(PathBuf, String)>> {
    let row: Option<String> = conn
        .query_row(
            "SELECT path FROM books WHERE path = ?1",
            params![path],
            |row| row.get(0),
        )
        .optional()?;
    Ok(row.map(|p| {
        let ext = Path::new(&p)
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        (PathBuf::from(p), ext)
    }))
}

/// All EPUB paths owned by one book root. The random feed asks the host for the
/// pool instead of receiving a copy of every path from the phone: a 100k-book
/// library would otherwise be a multi-megabyte POST body (and hit the HTTP body
/// limit long before the request reached this function).
pub fn root_book_paths_all(conn: &Connection, root_key: &str) -> Result<Vec<String>> {
    let Ok(root_id) = root_key.parse::<i64>() else {
        return Ok(Vec::new());
    };
    let mut stmt = conn
        .prepare("SELECT path FROM books WHERE root_id = ?1 AND format = 'epub' ORDER BY path")?;
    let rows = stmt.query_map(params![root_id], |row| row.get::<_, String>(0))?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

/// Random EPUBs for a fast-scan root. The client no longer keeps the whole
/// 100k-book list; it asks for one window at a time.
pub fn root_ebooks_random(
    conn: &Connection,
    root_key: &str,
    count: usize,
) -> Result<Vec<WireEbook>> {
    let Ok(root_id) = root_key.parse::<i64>() else {
        return Ok(Vec::new());
    };
    let mut stmt = conn.prepare(
        "SELECT path, title, author, size, has_cover, meta_scanned, root_id
         FROM books WHERE root_id = ?1 AND format = 'epub'
         ORDER BY RANDOM() LIMIT ?2",
    )?;
    let rows = stmt.query_map(params![root_id, count.min(200) as i64], wire_ebook_row)?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

/// Title/author search executed on the host so a large fast-scan root never
/// has to be mirrored into the phone's memory first.
pub fn root_ebooks_search(
    conn: &Connection,
    root_key: &str,
    query: &str,
    limit: usize,
) -> Result<Vec<WireEbook>> {
    let Ok(root_id) = root_key.parse::<i64>() else {
        return Ok(Vec::new());
    };
    let q = query.trim();
    if q.is_empty() {
        return Ok(Vec::new());
    }
    let escaped = q
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    let pattern = format!("%{escaped}%");
    let mut stmt = conn.prepare(
        "SELECT path, title, author, size, has_cover, meta_scanned, root_id
         FROM books
         WHERE root_id = ?1 AND format = 'epub'
           AND (title LIKE ?2 ESCAPE '\\' COLLATE NOCASE
                OR author LIKE ?2 ESCAPE '\\' COLLATE NOCASE)
         ORDER BY title COLLATE NOCASE
         LIMIT ?3",
    )?;
    let rows = stmt.query_map(
        params![root_id, pattern, limit.min(200) as i64],
        wire_ebook_row,
    )?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

fn wire_ebook_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<WireEbook> {
    let root_id: i64 = row.get(6)?;
    Ok(WireEbook {
        path: row.get(0)?,
        title: row.get(1)?,
        author: row.get(2)?,
        size: row.get(3)?,
        has_cover: row.get::<_, i64>(4)? != 0,
        meta_scanned: row.get::<_, i64>(5)? != 0,
        root_key: root_id.to_string(),
    })
}

/// Filters a client-supplied path list down to books that really belong to the
/// given book root. Only used as a compatibility fallback for older clients or
/// roots the host cannot resolve; the random feed never trusts paths blindly.
/// Root that owns one book path. Relay live requests use this to enforce the
/// device's folder grant for `/library/ebook/scan`.
pub fn book_root_id(conn: &Connection, path: &str) -> Result<Option<i64>> {
    let mut stmt = conn.prepare("SELECT root_id FROM books WHERE path = ?1 LIMIT 1")?;
    let mut rows = stmt.query(params![path])?;
    match rows.next()? {
        Some(row) => Ok(Some(row.get(0)?)),
        None => Ok(None),
    }
}

pub fn root_book_paths(conn: &Connection, root_key: &str, paths: &[String]) -> Result<Vec<String>> {
    let Ok(root_id) = root_key.parse::<i64>() else {
        return Ok(Vec::new());
    };
    let mut stmt = conn.prepare("SELECT 1 FROM books WHERE path = ?1 AND root_id = ?2 LIMIT 1")?;
    let mut out = Vec::new();
    for path in paths {
        let exists: Option<i64> = stmt
            .query_row(params![path, root_id], |row| row.get(0))
            .optional()?;
        if exists.is_some() {
            out.push(path.clone());
        }
    }
    Ok(out)
}

/// Metadata and lazy-scan state for one book, used by the on-demand endpoint.
pub struct BookScanInfo {
    pub path: PathBuf,
    pub format: String,
    pub title: String,
    pub author: String,
    pub size: i64,
    pub root_key: String,
    pub has_cover: bool,
    pub meta_scanned: bool,
}

pub fn book_scan_info(conn: &Connection, path: &str) -> Result<Option<BookScanInfo>> {
    let row = conn
        .query_row(
            "SELECT path, format, title, author, size, root_id, has_cover, meta_scanned
             FROM books WHERE path = ?1",
            params![path],
            |row| {
                Ok(BookScanInfo {
                    path: PathBuf::from(row.get::<_, String>(0)?),
                    format: row.get(1)?,
                    title: row.get(2)?,
                    author: row.get(3)?,
                    size: row.get(4)?,
                    root_key: row.get::<_, i64>(5)?.to_string(),
                    has_cover: row.get::<_, i64>(6)? != 0,
                    meta_scanned: row.get::<_, i64>(7)? != 0,
                })
            },
        )
        .optional()?;
    Ok(row)
}

/// Applies metadata parsed on demand to one fast-scanned book and persists it.
/// Missing fields keep the existing values, so repeated lazy scans are cheap and safe.
pub fn apply_book_meta(
    conn: &Connection,
    path: &str,
    meta: &crate::meta::BookMeta,
) -> Result<(String, String, bool)> {
    let title = meta
        .title
        .clone()
        .map(|t| t.trim().to_string())
        .filter(|t| !t.is_empty());
    let author = meta
        .author
        .clone()
        .map(|a| a.trim().to_string())
        .filter(|a| !a.is_empty());

    if let Some((mime, data)) = &meta.cover {
        conn.execute(
            "INSERT OR REPLACE INTO art(key, mime, data, size) VALUES (?1, ?2, ?3, ?4)",
            params![format!("book:{path}"), mime, data, data.len() as i64],
        )?;
    }

    let updated = conn.execute(
        "UPDATE books SET
            title = COALESCE(?1, title),
            author = COALESCE(?2, author),
            has_cover = CASE WHEN ?3 = 1 THEN 1 ELSE has_cover END,
            meta_scanned = 1
         WHERE path = ?4",
        params![
            title,
            author,
            if meta.cover.is_some() { 1 } else { 0 },
            path
        ],
    )?;
    if updated == 0 {
        return Err(anyhow!("书籍不存在: {path}"));
    }

    let (title, author, has_cover): (String, String, i64) = conn.query_row(
        "SELECT title, author, has_cover FROM books WHERE path = ?1",
        params![path],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
    )?;
    Ok((title, author, has_cover != 0))
}

pub fn art_by_key(conn: &Connection, key: &str) -> Result<Option<(String, Vec<u8>)>> {
    let row: Option<(String, Vec<u8>)> = conn
        .query_row(
            "SELECT mime, data FROM art WHERE key = ?1",
            params![key],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?;
    Ok(row)
}

pub fn track_art(conn: &Connection, id: &str) -> Result<Option<(String, Vec<u8>)>> {
    let key: Option<Option<String>> = if id.starts_with("f:") {
        conn.query_row(
            "SELECT art_key FROM tracks WHERE media_id = ?1 LIMIT 1",
            params![id],
            |row| row.get(0),
        )
        .optional()?
    } else {
        let Ok(numeric) = id.parse::<i64>() else {
            return Ok(None);
        };
        conn.query_row(
            "SELECT art_key FROM tracks WHERE id = ?1",
            params![numeric],
            |row| row.get(0),
        )
        .optional()?
    };
    match key.flatten() {
        Some(key) => art_by_key(conn, &key),
        None => Ok(None),
    }
}

pub fn audiobook_art(conn: &Connection, id: &str) -> Result<Option<(String, Vec<u8>)>> {
    art_by_key(conn, &format!("audiobook:{id}"))
}

pub fn book_art(conn: &Connection, path: &str) -> Result<Option<(String, Vec<u8>)>> {
    art_by_key(conn, &format!("book:{path}"))
}

// ------------------------------------------------------------- ebook archives

pub fn replace_root_archives(
    conn: &Connection,
    root_id: i64,
    shards: &[crate::ebook_archive::ArchiveShardRecord],
) -> Result<()> {
    let old_paths: Vec<String> = {
        let mut stmt =
            conn.prepare("SELECT file_path FROM ebook_archives WHERE root_id = ?1")?;
        let mut rows = stmt.query(params![root_id])?;
        let mut out = Vec::new();
        while let Some(row) = rows.next()? {
            out.push(row.get(0)?);
        }
        out
    };
    let keep: std::collections::HashSet<&str> =
        shards.iter().map(|s| s.file_path.as_str()).collect();

    let tx = conn.unchecked_transaction()?;
    tx.execute(
        "DELETE FROM ebook_archives WHERE root_id = ?1",
        params![root_id],
    )?;
    {
        let mut stmt = tx.prepare(
            "INSERT INTO ebook_archives(
                id, root_id, group_id, shard_index, shard_total, file_path, file_name,
                book_count, readable_books, size_bytes, sha256, built_at
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
        )?;
        for s in shards {
            stmt.execute(params![
                s.id,
                s.root_id,
                s.group_id,
                s.shard_index,
                s.shard_total,
                s.file_path,
                s.file_name,
                s.book_count,
                s.readable_books,
                s.size_bytes,
                s.sha256,
                s.built_at,
            ])?;
        }
    }
    tx.commit()?;

    for p in old_paths {
        if !keep.contains(p.as_str()) {
            let _ = std::fs::remove_file(p);
        }
    }
    bump_library_version(conn)?;
    Ok(())
}

pub fn list_archives(
    conn: &Connection,
    root_id: Option<i64>,
) -> Result<Vec<crate::ebook_archive::ArchiveShardRecord>> {
    let sql = if root_id.is_some() {
        "SELECT id, root_id, group_id, shard_index, shard_total, file_path, file_name,
                book_count, readable_books, size_bytes, sha256, built_at
         FROM ebook_archives WHERE root_id = ?1 ORDER BY shard_index ASC"
    } else {
        "SELECT id, root_id, group_id, shard_index, shard_total, file_path, file_name,
                book_count, readable_books, size_bytes, sha256, built_at
         FROM ebook_archives ORDER BY root_id ASC, shard_index ASC"
    };
    let mut stmt = conn.prepare(sql)?;
    let map_row = |row: &rusqlite::Row<'_>| -> rusqlite::Result<crate::ebook_archive::ArchiveShardRecord> {
        Ok(crate::ebook_archive::ArchiveShardRecord {
            id: row.get(0)?,
            root_id: row.get(1)?,
            group_id: row.get(2)?,
            shard_index: row.get(3)?,
            shard_total: row.get(4)?,
            file_path: row.get(5)?,
            file_name: row.get(6)?,
            book_count: row.get(7)?,
            readable_books: row.get(8)?,
            size_bytes: row.get(9)?,
            sha256: row.get(10)?,
            built_at: row.get(11)?,
        })
    };
    let mut out = Vec::new();
    if let Some(rid) = root_id {
        let mut rows = stmt.query(params![rid])?;
        while let Some(r) = rows.next()? {
            out.push(map_row(r)?);
        }
    } else {
        let mut rows = stmt.query([])?;
        while let Some(r) = rows.next()? {
            out.push(map_row(r)?);
        }
    }
    Ok(out)
}

pub fn archive_by_id(
    conn: &Connection,
    id: &str,
) -> Result<Option<crate::ebook_archive::ArchiveShardRecord>> {
    conn.query_row(
        "SELECT id, root_id, group_id, shard_index, shard_total, file_path, file_name,
                book_count, readable_books, size_bytes, sha256, built_at
         FROM ebook_archives WHERE id = ?1",
        params![id],
        |row| {
            Ok(crate::ebook_archive::ArchiveShardRecord {
                id: row.get(0)?,
                root_id: row.get(1)?,
                group_id: row.get(2)?,
                shard_index: row.get(3)?,
                shard_total: row.get(4)?,
                file_path: row.get(5)?,
                file_name: row.get(6)?,
                book_count: row.get(7)?,
                readable_books: row.get(8)?,
                size_bytes: row.get(9)?,
                sha256: row.get(10)?,
                built_at: row.get(11)?,
            })
        },
    )
    .optional()
    .map_err(Into::into)
}

pub fn delete_root_archives(conn: &Connection, root_id: i64) -> Result<Vec<String>> {
    let paths: Vec<String> = {
        let mut stmt =
            conn.prepare("SELECT file_path FROM ebook_archives WHERE root_id = ?1")?;
        let mut rows = stmt.query(params![root_id])?;
        let mut out = Vec::new();
        while let Some(row) = rows.next()? {
            out.push(row.get(0)?);
        }
        out
    };
    conn.execute(
        "DELETE FROM ebook_archives WHERE root_id = ?1",
        params![root_id],
    )?;
    for p in &paths {
        let _ = std::fs::remove_file(p);
    }
    bump_library_version(conn)?;
    Ok(paths)
}

/// Reuses an existing book root for `path`, or creates one. Used when
/// restoring compressed archives from disk: restoring the same folder twice
/// must attach to the same root instead of failing on the path uniqueness
/// constraint.
pub fn ensure_book_root(
    conn: &Connection,
    path: &str,
    display_name: &str,
) -> Result<(RootInfo, bool)> {
    let raw = PathBuf::from(path);
    if !raw.is_dir() {
        return Err(anyhow!("目录不存在或不可访问: {path}"));
    }
    let canonical = raw
        .canonicalize()
        .with_context(|| format!("无法解析目录路径: {path}"))?
        .to_string_lossy()
        .to_string();

    if let Some(id) = conn
        .query_row(
            "SELECT id FROM roots WHERE path = ?1 AND kind = ?2",
            params![canonical, KIND_BOOK],
            |row| row.get::<_, i64>(0),
        )
        .optional()?
    {
        return Ok((get_root(conn, id)?, false));
    }

    let name = display_name.trim();
    let name = if name.is_empty() {
        Path::new(&canonical)
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_else(|| canonical.clone())
    } else {
        name.to_string()
    };

    conn.execute(
        "INSERT INTO roots(path, kind, music_mode, fast_scan, display_name, created_at)
         VALUES (?1, ?2, NULL, 0, ?3, ?4)",
        params![canonical, KIND_BOOK, name, now_ms()],
    )?;
    let id = conn.last_insert_rowid();
    bump_library_version(conn)?;
    Ok((get_root(conn, id)?, true))
}

/// Replaces the archive rows of one archive group without touching shard
/// files on disk. Restoring is idempotent: rows are keyed by
/// `{group_id}:{shard_index}` and re-importing the same folder rewrites them.
pub fn upsert_group_archives(
    conn: &Connection,
    root_id: i64,
    group_id: &str,
    shards: &[crate::ebook_archive::ArchiveShardRecord],
) -> Result<()> {
    let tx = conn.unchecked_transaction()?;
    tx.execute(
        "DELETE FROM ebook_archives WHERE root_id = ?1 AND group_id = ?2",
        params![root_id, group_id],
    )?;
    {
        let mut stmt = tx.prepare(
            "INSERT OR REPLACE INTO ebook_archives(
                id, root_id, group_id, shard_index, shard_total, file_path, file_name,
                book_count, readable_books, size_bytes, sha256, built_at
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
        )?;
        for s in shards {
            stmt.execute(params![
                s.id,
                root_id,
                group_id,
                s.shard_index,
                s.shard_total,
                s.file_path,
                s.file_name,
                s.book_count,
                s.readable_books,
                s.size_bytes,
                s.sha256,
                s.built_at,
            ])?;
        }
    }
    tx.commit()?;
    bump_library_version(conn)?;
    Ok(())
}

/// Upserts one archive group while keeping the existing SHA-256 when the
/// incoming record does not carry one. A resumed build adopts finalized
/// shards from disk without re-hashing them, so the DB value must survive the
/// per-shard persistence callbacks.
pub fn upsert_group_archives_preserving_sha(
    conn: &Connection,
    root_id: i64,
    group_id: &str,
    shards: &[crate::ebook_archive::ArchiveShardRecord],
) -> Result<()> {
    let existing: std::collections::HashMap<String, String> = {
        let mut stmt = conn.prepare(
            "SELECT id, sha256 FROM ebook_archives WHERE root_id = ?1 AND group_id = ?2",
        )?;
        let mut rows = stmt.query(params![root_id, group_id])?;
        let mut map = std::collections::HashMap::new();
        while let Some(row) = rows.next()? {
            map.insert(row.get::<_, String>(0)?, row.get::<_, String>(1)?);
        }
        map
    };

    let merged: Vec<crate::ebook_archive::ArchiveShardRecord> = shards
        .iter()
        .map(|shard| {
            let mut record = shard.clone();
            if record.sha256.is_empty() {
                if let Some(sha) = existing.get(&record.id) {
                    record.sha256 = sha.clone();
                }
            }
            record
        })
        .collect();

    upsert_group_archives(conn, root_id, group_id, &merged)
}

/// Same as `replace_root_archives`, but keeps existing SHA-256 values for
/// records that do not carry one. Adopted shards are read from disk without
/// being hashed again, so the final rewrite must not blank out checksums that
/// are already stored.
pub fn replace_root_archives_preserving_sha(
    conn: &Connection,
    root_id: i64,
    shards: &[crate::ebook_archive::ArchiveShardRecord],
) -> Result<()> {
    let existing: std::collections::HashMap<String, String> = {
        let mut stmt = conn.prepare("SELECT id, sha256 FROM ebook_archives WHERE root_id = ?1")?;
        let mut rows = stmt.query(params![root_id])?;
        let mut map = std::collections::HashMap::new();
        while let Some(row) = rows.next()? {
            map.insert(row.get::<_, String>(0)?, row.get::<_, String>(1)?);
        }
        map
    };

    let merged: Vec<crate::ebook_archive::ArchiveShardRecord> = shards
        .iter()
        .map(|shard| {
            let mut record = shard.clone();
            if record.sha256.is_empty() {
                if let Some(sha) = existing.get(&record.id) {
                    record.sha256 = sha.clone();
                }
            }
            record
        })
        .collect();

    replace_root_archives(conn, root_id, &merged)
}

/// Debug helper used by the scan pipeline to keep album cover keys stable.
#[allow(dead_code)]
pub fn album_art_key(root_id: i64, dir: &Path) -> String {
    format!(
        "album:{root_id}:{}",
        sha1_hex(dir.to_string_lossy().as_bytes())
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_conn() -> Connection {
        let conn = Connection::open_in_memory().unwrap();
        conn.execute_batch(SCHEMA).unwrap();
        conn.execute_batch(VIDEO_SCHEMA).unwrap();
        conn.execute_batch(ARCHIVE_SCHEMA).unwrap();
        conn
    }

    #[test]
    fn version_bumps_are_cheap_and_stable_across_restarts() {
        let conn = test_conn();
        // First call seeds the version.
        let v1 = refresh_library_version(&conn).unwrap();
        assert!(v1 > 0);
        // Nothing changed: the version must stay put.
        assert_eq!(refresh_library_version(&conn).unwrap(), v1);

        // A bump moves it without hashing anything, and the next refresh only
        // re-anchors the signature instead of bumping a second time.
        let v2 = bump_library_version(&conn).unwrap();
        assert!(v2 > v1);
        assert_eq!(refresh_library_version(&conn).unwrap(), v2);
        assert_eq!(refresh_library_version(&conn).unwrap(), v2);

        // Real content changes still move it.
        conn.execute(
            "INSERT INTO roots(id, path, kind, display_name, created_at)
             VALUES (1, '/x', 'music', 'X', 0)",
            [],
        )
        .unwrap();
        let v3 = refresh_library_version(&conn).unwrap();
        assert!(v3 > v2);
    }

    #[test]
    fn root_book_paths_all_lists_only_root_epubs() {
        let conn = test_conn();
        conn.execute(
            "INSERT INTO roots(id, path, kind, display_name, created_at)
             VALUES (1, '/books', 'book', 'Books', 0),
                    (2, '/other', 'book', 'Other', 0)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO books(path, root_id, rel_path, file_name, title, format)
             VALUES ('/books/a.epub', 1, 'a.epub', 'a.epub', 'A', 'epub'),
                    ('/books/b.mobi', 1, 'b.mobi', 'b.mobi', 'B', 'mobi'),
                    ('/other/c.epub', 2, 'c.epub', 'c.epub', 'C', 'epub')",
            [],
        )
        .unwrap();

        assert_eq!(
            root_book_paths_all(&conn, "1").unwrap(),
            vec!["/books/a.epub".to_string()]
        );
        assert!(root_book_paths_all(&conn, "unknown").unwrap().is_empty());
    }

    #[test]
    fn fast_scan_roots_are_lazy_but_searchable() {
        let conn = test_conn();
        conn.execute(
            "INSERT INTO roots(id, path, kind, display_name, created_at, fast_scan)
             VALUES (1, '/fast', 'book', 'Fast', 0, 1),
                    (2, '/normal', 'book', 'Normal', 0, 0)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO books(path, root_id, rel_path, file_name, title, author, format)
             VALUES ('/fast/a.epub', 1, 'a.epub', 'a.epub', 'Alpha', 'Ann', 'epub'),
                    ('/normal/b.epub', 2, 'b.epub', 'b.epub', 'Beta', 'Bob', 'epub')",
            [],
        )
        .unwrap();

        let snapshot_books = books_not_fast_scan(&conn).unwrap();
        assert_eq!(snapshot_books.len(), 1);
        assert_eq!(snapshot_books[0].path, "/normal/b.epub");

        let searched = root_ebooks_search(&conn, "1", "alp", 10).unwrap();
        assert_eq!(searched.len(), 1);
        assert_eq!(searched[0].path, "/fast/a.epub");
        assert_eq!(searched[0].root_key, "1");

        let random = root_ebooks_random(&conn, "1", 10).unwrap();
        assert_eq!(random.len(), 1);
        assert!(root_ebooks_search(&conn, "1", "nomatch", 10).unwrap().is_empty());

        // The relay index must still contain fast-scan books so their file ids
        // can be authorized for download through the relay.
        let index = wire_index(&conn).unwrap();
        let ebooks = index.get("ebooks").unwrap().as_array().unwrap();
        assert_eq!(ebooks.len(), 2);
        assert!(ebooks
            .iter()
            .any(|b| b["path"] == "/fast/a.epub" && b["rootKey"] == "1"));
        assert!(ebooks
            .iter()
            .any(|b| b["path"] == "/normal/b.epub" && b["rootKey"] == "2"));
    }
}
