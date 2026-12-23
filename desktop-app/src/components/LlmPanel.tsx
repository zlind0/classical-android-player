import { invoke } from "@tauri-apps/api/core";
import { useEffect, useState } from "react";

type Config = Record<"language" | "url" | "model" | "key" | "translation" | "composition" | "movement", string>;
const empty: Config = { language: "", url: "", model: "", key: "", translation: "", composition: "", movement: "" };

export function LlmPanel({ onClose, onToast }: { onClose: () => void; onToast: (message: string) => void }) {
  const [config, setConfig] = useState(empty);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [status, setStatus] = useState("");

  useEffect(() => {
    invoke<Config>("llm_settings").then(setConfig).catch(e => setError(String(e))).finally(() => setBusy(false));
  }, []);

  function field(name: keyof Config) {
    return {
      value: config[name], disabled: busy, spellCheck: false, autoComplete: "off",
      onChange: (e: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) => {
        setConfig({ ...config, [name]: e.target.value });
        setStatus("");
      },
    };
  }

  async function run(action: "save" | "restore" | "backup" | "test") {
    setBusy(true);
    setError("");
    setStatus("");
    try {
      const settings = { ...config, language: config.language.trim(), url: config.url.trim(), model: config.model.trim(), key: config.key.trim() };
      if (action === "save") {
        await invoke("save_llm", { config: settings });
        onToast("已保存 LLM 设置");
        onClose();
      } else if (action === "test") {
        await invoke("test_llm", { config: settings });
        setStatus("模型连接成功");
      } else {
        const restore = action === "restore";
        if (!await invoke<boolean>("llm_backup", { restore })) return;
        if (restore) setConfig(await invoke<Config>("llm_settings"));
        setStatus(restore ? "已恢复并应用 LLM 设置" : "已导出 LLM 设置");
      }
    } catch (e) {
      setError(String(e));
    } finally {
      setBusy(false);
    }
  }

  return <div className="relay-overlay">
    <div className="relay-card" role="dialog" aria-modal="true" aria-label="LLM 设置">
      <header className="relay-head">
        <div><h2>LLM 设置</h2><p>在播放器开启翻译或讲解后，缺少缓存时会向模型发送曲目信息。</p></div>
        <button className="icon-btn" onClick={onClose} title="关闭">×</button>
      </header>
      <section className="relay-section">
        <h3>OpenAI 兼容服务</h3>
        <label>服务地址<input className="relay-input" placeholder="https://api.openai.com/v1/chat/completions" {...field("url")} /></label>
        <label>模型名称<input className="relay-input" placeholder="输入服务提供的模型 ID" {...field("model")} /></label>
        <label>API Key<input type="password" className="relay-input" placeholder="本地服务可留空" {...field("key")} /></label>
        <p className="relay-hint">三项均留空时沿用环境变量。朗读另需配置晓晓语音。</p>
      </section>
      <section className="relay-section">
        <h3>翻译与讲解</h3>
        <label>翻译目标语言<input className="relay-input" maxLength={35} placeholder="简体中文（请与手机端保持一致）" {...field("language")} /></label>
        {([["translation", "曲名翻译", "保留作品编号、调性和速度标记"],
           ["composition", "作品讲解", "介绍时代背景、作曲家和作品系列"],
           ["movement", "乐章讲解", "介绍乐章的旋律、节奏和聆听要点"]] as const).map(([name, label, hint]) =>
          <label key={name}>{label}提示词<textarea rows={2} className="relay-textarea" placeholder={hint} {...field(name)} /></label>)}
      </section>
      <section className="relay-section">
        <h3>备份</h3>
        <p className="relay-hint">导出已保存的设置，含明文 API Key。恢复会立即替换当前设置。</p>
        <div className="relay-actions">
          <button className="btn ghost small" disabled={busy} onClick={() => run("backup")}>导出备份</button>
          <button className="btn ghost small" disabled={busy} onClick={() => run("restore")}>恢复备份</button>
        </div>
      </section>
      {error && <div className="banner error">{error}</div>}
      <div className="relay-actions" aria-live="polite">
        <button className="btn ghost" disabled={busy} onClick={() => run("test")}>测试连接</button>
        <span style={{ flex: 1 }}>{busy ? "处理中…" : status}</span>
        <button className="btn ghost" onClick={onClose}>取消</button>
        <button className="btn primary" disabled={busy} onClick={() => run("save")}>保存</button>
      </div>
    </div>
  </div>;
}
