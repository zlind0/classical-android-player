use serde::{Deserialize, Serialize};
use std::{fs, path::Path, sync::OnceLock};
use tauri_plugin_dialog::DialogExt;

static SETTINGS: OnceLock<std::path::PathBuf> = OnceLock::new();

pub fn init(dir: &Path) {
    let _ = SETTINGS.set(dir.join("llm.json"));
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Config {
    pub language: String,
    pub url: String,
    pub model: String,
    pub key: String,
    pub translation: String,
    pub composition: String,
    pub movement: String,
}

#[derive(Serialize, Deserialize)]
struct Backup {
    version: u32,
    llm: Config,
}

impl Config {
    pub fn validate(&self) -> Result<(), String> {
        if self.language.chars().count() > 35 {
            return Err("翻译目标语言不能超过 35 个字符".into());
        }
        if self.url.is_empty() && self.model.is_empty() && self.key.is_empty() {
            return Ok(());
        }
        let url = reqwest::Url::parse(&self.url).map_err(|_| "请输入完整的 API 地址")?;
        if !matches!(url.scheme(), "http" | "https") || self.model.trim().is_empty() {
            return Err("请填写 HTTP(S) 地址和模型名称".into());
        }
        Ok(())
    }

    fn write(&self, path: &Path) -> Result<(), String> {
        self.validate()?;
        crate::relay_receiver::write_private(
            path,
            &Backup {
                version: 1,
                llm: self.clone(),
            },
        )
        .map_err(|e| e.to_string())
    }

    fn read(path: &Path) -> Result<Self, String> {
        let backup: Backup = serde_json::from_slice(&fs::read(path).map_err(|e| e.to_string())?)
            .map_err(|_| "无法读取 LLM 配置")?;
        if backup.version != 1 {
            return Err("不支持的 LLM 备份版本".into());
        }
        backup.llm.validate()?;
        Ok(backup.llm)
    }
}

#[tauri::command]
pub fn llm_settings() -> Result<Config, String> {
    let path = SETTINGS.get().ok_or("配置目录不可用")?;
    if path.try_exists().map_err(|e| e.to_string())? {
        Config::read(path)
    } else {
        Ok(Config::default())
    }
}

pub fn active(mut config: Config) -> Option<Config> {
    if config.url.is_empty() {
        config.url = std::env::var("POD_LLM_URL").ok()?;
        config.model = std::env::var("POD_LLM_MODEL").ok()?;
        config.key = std::env::var("POD_LLM_KEY").unwrap_or_default();
    }
    config.validate().ok()?;
    (!config.url.is_empty()).then_some(config)
}

#[tauri::command]
pub fn save_llm(config: Config) -> Result<(), String> {
    config.write(SETTINGS.get().ok_or("配置目录不可用")?)?;
    crate::web_player::settings_changed();
    Ok(())
}

#[tauri::command]
pub async fn llm_backup(app: tauri::AppHandle, restore: bool) -> Result<bool, String> {
    let dialog = app.dialog().file().add_filter("LLM 设置备份", &["json"]);
    let selected = if restore {
        dialog.blocking_pick_file()
    } else {
        dialog.set_file_name("llm-backup.json").blocking_save_file()
    };
    let Some(file) = selected else {
        return Ok(false);
    };
    let path = file.into_path().map_err(|e| e.to_string())?;
    if restore {
        save_llm(Config::read(&path)?)?;
    } else {
        llm_settings()?.write(&path)?;
    }
    Ok(true)
}

#[test]
fn backup_round_trip() {
    let dir = std::env::temp_dir().join(uuid::Uuid::new_v4().to_string());
    fs::create_dir_all(&dir).unwrap();
    let saved = dir.join("llm.json");
    let backup = dir.join("backup.json");
    let explicit = Config {
        language: "繁體中文".into(),
        url: "http://localhost:8000/v1/chat/completions".into(),
        model: "test".into(),
        key: "secret".into(),
        composition: "作品".into(),
        movement: "乐章".into(),
        translation: "翻译".into(),
    };
    for (original, changed) in [
        (explicit.clone(), Config::default()),
        (Config::default(), explicit),
    ] {
        original.write(&saved).unwrap();
        Config::read(&saved).unwrap().write(&backup).unwrap();
        changed.write(&saved).unwrap();
        Config::read(&backup).unwrap().write(&saved).unwrap();
        assert_eq!(
            serde_json::to_value(Config::read(&saved).unwrap()).unwrap(),
            serde_json::to_value(original).unwrap()
        );
    }
    fs::remove_dir_all(dir).unwrap();
}
