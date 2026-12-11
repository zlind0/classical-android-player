use anyhow::{ensure, Result};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{Map, Value};
use std::{net::SocketAddrV4, path::Path, time::Duration};

const COLLECTIONS: [&str; 5] = ["music", "audiobooks", "ebookRoots", "ebooks", "videoRoots"];

pub struct Catalog {
    pub id: String,
    pub version: Option<i64>,
    pub snapshot: Value,
}

fn open(dir: &Path) -> Result<Connection> {
    let conn = Connection::open(dir.join("remote-libraries.sqlite3"))?;
    conn.busy_timeout(Duration::from_secs(5))?;
    conn.execute_batch(
        "PRAGMA journal_mode=WAL;
         PRAGMA foreign_keys=ON;
         CREATE TABLE IF NOT EXISTS catalogs (
             device TEXT PRIMARY KEY, version INTEGER, metadata TEXT NOT NULL
         );
         CREATE TABLE IF NOT EXISTS addresses (
             address TEXT PRIMARY KEY, device TEXT NOT NULL REFERENCES catalogs(device)
         );
         CREATE TABLE IF NOT EXISTS catalog_items (
             device TEXT NOT NULL REFERENCES catalogs(device), collection TEXT NOT NULL,
             position INTEGER NOT NULL, metadata TEXT NOT NULL,
             PRIMARY KEY(device, collection, position)
         ) WITHOUT ROWID;",
    )?;
    Ok(conn)
}

pub fn read(dir: &Path, address: SocketAddrV4, expected: Option<&str>) -> Result<Option<Catalog>> {
    let mut conn = open(dir)?;
    let tx = conn.transaction()?;
    let cached: Option<(String, Option<i64>, String)> = tx
        .query_row(
            "SELECT device, version, metadata FROM catalogs WHERE device = COALESCE(?1,
            (SELECT device FROM addresses WHERE address=?2))",
            params![expected, address.to_string()],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .optional()?;
    let Some((id, version, metadata)) = cached else {
        return Ok(None);
    };
    let mut metadata: Map<String, Value> = serde_json::from_str(&metadata)?;
    {
        let mut stmt = tx.prepare(
            "SELECT metadata FROM catalog_items
            WHERE device=?1 AND collection=?2 ORDER BY position",
        )?;
        for name in COLLECTIONS {
            let values = stmt
                .query_map(params![id, name], |row| row.get::<_, String>(0))?
                .map(|row| Ok(serde_json::from_str(&row?)?))
                .collect::<Result<Vec<Value>>>()?;
            metadata.insert(name.to_owned(), Value::Array(values));
        }
    }
    tx.commit()?;
    Ok(Some(Catalog {
        id,
        version,
        snapshot: Value::Object(metadata),
    }))
}

pub fn replace(
    dir: &Path,
    address: SocketAddrV4,
    expected: Option<&str>,
    snapshot: &Value,
) -> Result<()> {
    let id = snapshot["deviceId"]
        .as_str()
        .filter(|id| !id.is_empty())
        .unwrap_or_default();
    ensure!(
        !id.is_empty() && expected.is_none_or(|expected| expected == id),
        "unexpected device"
    );
    ensure!(snapshot["music"].is_array(), "invalid media catalog");
    let mut metadata = snapshot.as_object().cloned().unwrap_or_default();
    let collections = COLLECTIONS.map(|key| (key, metadata.remove(key)));
    let mut conn = open(dir)?;
    let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    let version = snapshot["libraryUpdatedAt"].as_i64();
    let previous: Option<i64> = tx
        .query_row(
            "SELECT version FROM catalogs WHERE device=?1",
            [id],
            |row| row.get(0),
        )
        .optional()?
        .flatten();
    if !matches!((version, previous), (Some(version), Some(previous)) if version < previous) {
        tx.execute(
            "INSERT INTO catalogs(device, version, metadata) VALUES(?1,?2,?3)
            ON CONFLICT(device) DO UPDATE SET version=excluded.version, metadata=excluded.metadata",
            params![id, version, serde_json::to_string(&metadata)?],
        )?;
        tx.execute("DELETE FROM catalog_items WHERE device=?1", [id])?;
        let mut insert = tx.prepare("INSERT INTO catalog_items VALUES (?1,?2,?3,?4)")?;
        for (collection, items) in collections {
            if let Some(Value::Array(items)) = items {
                for (index, item) in items.into_iter().enumerate() {
                    insert.execute(params![id, collection, index as i64, item.to_string()])?;
                }
            }
        }
    }
    tx.execute(
        "INSERT INTO addresses(address, device) VALUES(?1,?2)
        ON CONFLICT(address) DO UPDATE SET device=excluded.device",
        params![address.to_string(), id],
    )?;
    tx.commit()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn catalog_round_trip_preserves_order_and_follows_device_identity() {
        let dir = std::env::temp_dir().join(format!("pod-catalog-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let old_address = "192.168.1.20:8080".parse().unwrap();
        let new_address = "192.168.1.21:8080".parse().unwrap();
        let snapshot = json!({
            "deviceId": "phone", "libraryUpdatedAt": 8, "music": [
                {"id": "2", "title": "Second", "hasArt": true},
                {"id": "1", "title": "First"}
            ], "audiobooks": [{"id": "book", "chapters": [{"path": "/music/chapter.m4b"}]}],
        });
        replace(&dir, old_address, Some("phone"), &snapshot).unwrap();
        let cached = read(&dir, new_address, Some("phone")).unwrap().unwrap();
        assert_eq!(cached.version, Some(8));
        assert_eq!(cached.snapshot["music"], snapshot["music"]);
        assert_eq!(cached.snapshot["audiobooks"], snapshot["audiobooks"]);
        assert!(read(&dir, old_address, Some("different-device"))
            .unwrap()
            .is_none());
        assert!(replace(&dir, old_address, Some("different-device"), &snapshot).is_err());
        replace(
            &dir,
            new_address,
            None,
            &json!({
                "deviceId": "phone", "libraryUpdatedAt": 7, "music": []
            }),
        )
        .unwrap();
        assert_eq!(
            read(&dir, new_address, None).unwrap().unwrap().snapshot["music"],
            snapshot["music"]
        );
        std::fs::remove_dir_all(dir).unwrap();
    }
}
