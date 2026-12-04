import { useState } from "react";
import type { ArchiveBookError } from "../api";
import { CloseIcon } from "./Icons";

interface ArchiveErrorsDialogProps {
  rootName: string;
  errors: ArchiveBookError[];
  onClose: () => void;
}

export function ArchiveErrorsDialog({ rootName, errors, onClose }: ArchiveErrorsDialogProps) {
  const [copied, setCopied] = useState(false);

  const copyAll = async () => {
    const text = errors.map((err) => `${err.filePath}\n${err.message}`).join("\n\n");
    try {
      await navigator.clipboard.writeText(text);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 2000);
    } catch {
      // clipboard may be unavailable; keep the dialog usable
    }
  };

  return (
    <div
      className="modal-backdrop"
      onMouseDown={(event) => event.target === event.currentTarget && onClose()}
    >
      <div className="modal archive-errors-modal">
        <div className="modal-head">
          <h2>构建报错 · {rootName}</h2>
          <button className="icon-btn" onClick={onClose} title="关闭">
            <CloseIcon />
          </button>
        </div>

        <div className="archive-errors-summary">
          共 {errors.length} 本书解析失败，未写入压缩库。
        </div>

        <div className="archive-errors-list">
          {errors.map((err, index) => (
            <div className="archive-error-card" key={`${err.filePath}:${index}`}>
              <div className="archive-error-file">{err.fileName}</div>
              <div className="archive-error-path" title={err.filePath}>
                {err.filePath}
              </div>
              <div className="archive-error-message">{err.message}</div>
            </div>
          ))}
        </div>

        <div className="modal-actions">
          <button className="btn ghost" onClick={copyAll}>
            {copied ? "已复制" : "复制全部"}
          </button>
          <button className="btn primary" onClick={onClose}>
            关闭
          </button>
        </div>
      </div>
    </div>
  );
}
