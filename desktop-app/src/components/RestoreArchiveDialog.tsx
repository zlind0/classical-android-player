import { formatBytes, type ArchiveLibraryPreview } from "../api";
import { CloseIcon } from "./Icons";

interface RestoreArchiveDialogProps {
  dir: string;
  libraries: ArchiveLibraryPreview[];
  busy: boolean;
  error: string | null;
  computeSha256: boolean;
  onToggleSha: (value: boolean) => void;
  onCancel: () => void;
  onConfirm: () => void;
}

const formatDate = (ms: number) => {
  if (!ms) return "未知时间";
  const date = new Date(ms);
  if (Number.isNaN(date.getTime())) return "未知时间";
  return date.toLocaleString();
};

export function RestoreArchiveDialog({
  dir,
  libraries,
  busy,
  error,
  computeSha256,
  onToggleSha,
  onCancel,
  onConfirm,
}: RestoreArchiveDialogProps) {
  const totalShards = libraries.reduce((sum, lib) => sum + lib.shardCount, 0);
  const totalBooks = libraries.reduce((sum, lib) => sum + lib.bookCount, 0);
  const totalBytes = libraries.reduce((sum, lib) => sum + lib.sizeBytes, 0);
  const hasMissing = libraries.some((lib) => lib.missingShards.length > 0);

  return (
    <div
      className="modal-backdrop"
      onMouseDown={(event) => event.target === event.currentTarget && !busy && onCancel()}
    >
      <div className="modal">
        <div className="modal-head">
          <h2>还原压缩库</h2>
          <button className="icon-btn" onClick={onCancel} disabled={busy} title="关闭">
            <CloseIcon />
          </button>
        </div>

        <div className="modal-path" title={dir}>
          {dir}
        </div>

        <div className="field">
          <label>检测到的压缩书库</label>
          <div className="restore-list">
            {libraries.map((library) => (
              <div className="restore-card" key={`${library.dir}:${library.groupId}`}>
                <div className="restore-card-head">
                  <strong>{library.libraryName}</strong>
                  <span className="pill">
                    {library.shardCount}/{library.shardTotal} 片 · {library.bookCount} 本 ·{" "}
                    {formatBytes(library.sizeBytes)}
                  </span>
                </div>
                <div className="restore-card-path" title={library.dir}>
                  {library.dir}
                </div>
                <div className="restore-card-meta">
                  构建于 {formatDate(library.builtAt)}
                  {library.sourceRootPath ? ` · 源目录 ${library.sourceRootPath}` : ""}
                </div>
                {library.missingShards.length > 0 && (
                  <div className="restore-card-warn">
                    缺少第 {library.missingShards.join("、")} 片，恢复后该分片内容将不可用。
                  </div>
                )}
              </div>
            ))}
          </div>
        </div>

        <div className="restore-summary">
          共 {libraries.length} 个书库 · {totalShards} 个分片 · {totalBooks} 本 ·{" "}
          {formatBytes(totalBytes)}
        </div>

        <label className={`check-card ${computeSha256 ? "active" : ""}`}>
          <input
            type="checkbox"
            checked={computeSha256}
            disabled={busy}
            onChange={(event) => onToggleSha(event.target.checked)}
          />
          <span>
            <strong>校验文件并计算 SHA256</strong>
            <em>
              手机端下载分片时会核对校验值。开启后还原需要完整读一遍所有分片（较慢）；
              关闭则立即完成，不影响阅读与下载。
            </em>
          </span>
        </label>

        <div className="notice">
          <span>
            还原只会重建书库索引，不会移动或复制分片文件。已存在的同名目录会被复用，
            重复还原同一个目录不会产生重复条目。恢复后的书库删除操作会同时删除分片文件。
          </span>
        </div>

        {hasMissing && (
          <div className="notice warn">
            <span>有分片缺失，建议先补齐文件再还原。</span>
          </div>
        )}

        {error && <div className="form-error">{error}</div>}

        <div className="modal-actions">
          <button className="btn ghost" onClick={onCancel} disabled={busy}>
            取消
          </button>
          <button className="btn primary" onClick={onConfirm} disabled={busy}>
            {busy ? "正在还原…" : "开始还原"}
          </button>
        </div>
      </div>
    </div>
  );
}
