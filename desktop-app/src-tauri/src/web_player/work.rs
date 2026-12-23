use super::*;
use base64::{engine::general_purpose::URL_SAFE, Engine};
use sha2::{Digest, Sha256};

// SongIntroController hashes a Gson-encoded array, including Gson's HTML escaping.
fn identity(fields: &[&str]) -> String {
    let normalized: Vec<_> = fields.iter().map(|s| s.trim().to_lowercase()).collect();
    let mut encoded = serde_json::to_string(&normalized).unwrap();
    for c in ['&', '<', '>', '=', '\'', '\u{2028}', '\u{2029}'] {
        encoded = encoded.replace(c, &format!("\\u{:04x}", c as u32));
    }
    format!("{:x}", Sha256::digest(encoded.as_bytes()))
}

#[derive(Deserialize)]
struct Track {
    id: String,
    title: String,
    artist: String,
    album: String,
    minor: String,
}

#[derive(Deserialize)]
pub(super) struct Work {
    device: String,
    major: String,
    tracks: Vec<Track>,
    index: usize,
}

pub(super) struct Intro {
    pub composition: Option<Value>,
    pub movement: Option<Value>,
    pub complete: bool,
}

impl Intro {
    pub fn combined(&self) -> Value {
        let lines: Vec<_> = [&self.composition, &self.movement]
            .into_iter()
            .filter_map(|e| e.as_ref()?["c"].as_str())
            .collect();
        if lines.is_empty() {
            Value::Null
        } else {
            json!({"c":lines.join("\n"), "complete":self.complete,
                "work":self.composition.as_ref().map(|e| &e["i"]),
                "movement":self.movement.as_ref().map(|e| &e["c"])})
        }
    }
}

impl Work {
    fn keys(&self) -> Result<(String, Option<String>), Failure> {
        let track = self
            .tracks
            .get(self.index)
            .ok_or((StatusCode::BAD_REQUEST, "曲目索引无效"))?;
        if self.major.trim().is_empty() || self.tracks.len() > 4096 {
            return Err((StatusCode::BAD_REQUEST, "作品信息无效"));
        }
        let ids: Vec<_> = self
            .tracks
            .iter()
            .map(|t| {
                let mut fields = vec!["track", &t.title, &t.artist, &t.album];
                let remote;
                if t.artist.trim().is_empty() || t.album.trim().is_empty() {
                    remote = format!("remote:{}:{}", self.device, URL_SAFE.encode(&t.id));
                    fields.push(&remote);
                }
                identity(&fields)
            })
            .collect();
        if ids.len() == 1 {
            return Ok((ids[0].clone(), None));
        }
        let mut fields: Vec<&str> = vec!["work", &self.major];
        fields.extend(ids.iter().map(String::as_str));
        let work = identity(&fields);
        let movement = identity(&["movement", &work, &self.index.to_string(), &track.minor]);
        Ok((work, Some(movement)))
    }

    pub fn lookup(&self, conn: &rusqlite::Connection) -> Result<Intro, Failure> {
        let (work, minor) = self.keys()?;
        let read = |kind: &str, id: &str| -> Result<Option<Value>, Failure> {
            let entry: Option<String> = conn.query_row(
                "SELECT entry FROM player_resources WHERE kind='intro' AND lang='' AND identity=?1",
                [json!([kind,id]).to_string()], |row| row.get(0)
            ).optional().map_err(internal)?;
            entry
                .map(|s| serde_json::from_str(&s))
                .transpose()
                .map_err(internal)
        };
        let composition = read("detailed", &work)?;
        let movement = match &minor {
            Some(id) => read("brief", id)?,
            None => None,
        };
        let complete = composition.is_some() && (minor.is_none() || movement.is_some());
        Ok(Intro {
            composition,
            movement,
            complete,
        })
    }

    pub async fn generate(
        &self,
        state: &HttpState,
        config: &crate::llm::Config,
    ) -> Result<Value, Failure> {
        let cached = self.lookup(&state.db.lock())?;
        if cached.complete {
            return Ok(cached.combined());
        }
        let (work, _) = self.keys()?;
        let track = &self.tracks[self.index];
        let mut content = json!({"composition":{"title":self.major,"artist":track.artist,"album":track.album},
            "need_composition":cached.composition.is_none()});
        let request_id = uuid::Uuid::new_v4().to_string();
        // Android batches missing movements within the current block of 100.
        let mut missing = BTreeMap::new();
        if self.tracks.len() > 1 {
            let conn = state.db.lock();
            let mut movements = Vec::new();
            let start = self.index / 100 * 100;
            for index in start..(start + 100).min(self.tracks.len()) {
                let title = &self.tracks[index].minor;
                let key = identity(&["movement", &work, &index.to_string(), title]);
                let exists: bool = conn.query_row(
                    "SELECT EXISTS(SELECT 1 FROM player_resources WHERE kind='intro' AND lang='' AND identity=?1)",
                    [json!(["brief",key]).to_string()], |row|row.get(0)).map_err(internal)?;
                if !exists {
                    let id = format!("{}{:02}", &request_id[..2], index - start);
                    movements.push(json!({"id":id,"title":title}));
                    missing.insert(id, (index, key));
                }
            }
            if !movements.is_empty() {
                content["movements"] = json!(movements);
            }
        }
        let bytes = run_worker(
            "generate",
            json!({"kind":"intro","config":config,"content":content}),
        )
        .await?;
        let invalid = (StatusCode::BAD_GATEWAY, "讲解格式不完整，请重试");
        let result: Value = serde_json::from_slice(&bytes).map_err(|_| invalid)?;
        let mut entries = Vec::new();
        if cached.composition.is_none() {
            let sections = result["composition"].as_array().ok_or(invalid)?;
            let mut lines = Vec::new();
            for kind in ["era", "composer", "work_series"] {
                let section = sections.iter().find(|s| s["type"] == kind).ok_or(invalid)?;
                lines.push(
                    section["text"]
                        .as_str()
                        .filter(|s| !s.trim().is_empty())
                        .ok_or(invalid)?,
                );
            }
            entries.push(json!({"t":self.major,"i":work,"k":"detailed","c":lines.join("\n"),
                "s":result["composition"].to_string(),"m":config.model,"ri":request_id,"rt":self.major}));
        }
        for (id, (index, key)) in missing {
            let Some(text) = result["movements"][&id]
                .as_str()
                .filter(|s| !s.trim().is_empty())
            else {
                if index == self.index {
                    return Err(invalid);
                }
                continue;
            };
            let item = &self.tracks[index];
            entries.push(
                json!({"t":item.title,"i":key,"k":"brief","c":text,"m":config.model,
                "ri":request_id,"rt":self.major,"mi":index,"mt":item.minor}),
            );
        }
        store_entries(state, INTRO, "", &entries)?;
        Ok(self.lookup(&state.db.lock())?.combined())
    }
}
