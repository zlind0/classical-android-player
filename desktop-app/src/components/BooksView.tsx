import { useMemo, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import type {
  ArchiveBuildProgress,
  ArchiveShardRecord,
  BookDto,
  RootInfo,
} from "../api";
import { formatBytes } from "../api";
import { Cover } from "./Cover";
import { SearchIcon } from "./Icons";

interface BooksViewProps {
  books: BookDto[];
  bookRoots: RootInfo[];
  archives: ArchiveShardRecord[];
  archiveProgress: Record<number, ArchiveBuildProgress>;
  buildingRoots: Record<number, boolean>;
  baseUrl: string;
  rootId: number | null;
  onBuildArchive: (rootId: number, shardSizeMb: number, outputDir: string | null) => void;
  onCancelArchive: (rootId: number) => void;
  onDeleteArchive: (rootId: number) => void;
  onRevealArchive: (rootId: number) => void;
}

const PHASE_LABELS: Record<string, string> = {
  discover: "扫描文件",
  dictionary: "训练 Zstd 字典",
  building: "解析与压缩",
  finalizing: "封装分片",
};

export function BooksView({
  books,
  bookRoots,
  archives,
  archiveProgress,
  buildingRoots,
  baseUrl,
  rootId,
  onBuildArchive,
  onCancelArchive,
  onDeleteArchive,
  onRevealArchive,
}: BooksViewProps) {
  const [query, setQuery] = useState("");
  const [shardSizeMb, setShardSizeMb] = useState<number>(1024);
  const [customOutputDir, setCustomOutputDir] = useState<string | null>(null);
  const [showShards, setShowShards] = useState(false);

  const visibleRoots = useMemo(
    () => (rootId === null ? bookRoots : bookRoots.filter((r) => r.id === rootId)),
    [bookRoots, rootId],
  );

  const filtered = useMemo(
    () => books.filter((book) => rootId === null || book.rootId === rootId),
    [books, rootId],
  );

  const matches = useMemo(() => {
    const search = query.trim().toLowerCase();
    if (!search) return filtered;
    return filtered.filter((book) =>
      [book.title, book.author, book.relPath].join(" ").toLowerCase().includes(search),
    );
  }, [filtered, query]);

  const pickOutputDir = async () => {
    try {
      const selected = await open({
        directory: true,
        multiple: false,
        title: "选择压缩书库输出目录（留空则使用默认位置）",
      });
      if (typeof selected === "string") {
        setCustomOutputDir(selected);
      }
    } catch {
      // ignore dialog cancellation
    }
  };

  if (filtered.length === 0 && visibleRoots.length === 0) {
    return (
      <div className="empty-state">
        <h3>还没有书籍</h3>
        <p>添加一个书籍文件夹，支持 EPUB、MOBI、AZW3。可直接在书库内构建 1GB 分片离线压缩包（Zstd + 400px AVIF 封面）。</p>
      </div>
    );
  }

  return (
    <div className="books-view">
      {visibleRoots.length > 0 && (
        <div className="archive-panel">
          <div className="archive-panel-head">
            <div>
              <strong>离线压缩书库（.podbooks.db）</strong>
              <span className="archive-panel-sub">
                解析清洗 EPUB/MOBI/AZW3 · Zstd 共享字典压缩 · 400px AVIF 封面 · 随机打散分片（各书库隔离）
              </span>
            </div>
            <div className="archive-controls">
              <label className="archive-select-label">
                分片上限
                <select
                  value={shardSizeMb}
                  onChange={(e) => setShardSizeMb(Number(e.target.value))}
                >
                  <option value={512}>512 MB</option>
                  <option value={1024}>1 GB</option>
                  <option value={2048}>2 GB</option>
                </select>
              </label>
              <button
                className="btn ghost small"
                onClick={pickOutputDir}
                title={customOutputDir ?? "默认保存在桌面端数据目录"}
              >
                {customOutputDir ? `输出：${customOutputDir.split("/").pop()}` : "默认输出目录"}
              </button>
              {customOutputDir && (
                <button
                  className="btn ghost small"
                  onClick={() => setCustomOutputDir(null)}
                >
                  重置目录
                </button>
              )}
              {archives.length > 0 && (
                <button
                  className="btn ghost small"
                  onClick={() => setShowShards((s) => !s)}
                >
                  {showShards ? "收起分片" : `查看分片 (${archives.length})`}
                </button>
              )}
            </div>
          </div>

          <div className="archive-roots-list">
            {visibleRoots.map((root) => {
              const rootShards = archives.filter((a) => a.rootId === root.id);
              const totalSize = rootShards.reduce((sum, s) => sum + s.sizeBytes, 0);
              const totalBooks = rootShards.reduce((sum, s) => sum + s.bookCount, 0);
              const building = Boolean(buildingRoots[root.id]);
              const prog = archiveProgress[root.id];
              const pct =
                prog && prog.total > 0
                  ? Math.min(100, Math.round((prog.processed / prog.total) * 100))
                  : 0;

              return (
                <div className="archive-root-card" key={root.id}>
                  <div className="archive-root-info">
                    <div className="archive-root-title">
                      <strong>{root.displayName}</strong>
                      {rootShards.length > 0 ? (
                        <span className="pill">
                          {rootShards.length} 片 · {totalBooks} 本 · {formatBytes(totalSize)}
                        </span>
                      ) : (
                        <span className="archive-empty-tag">尚未构建</span>
                      )}
                    </div>
                    {building && prog ? (
                      <div className="archive-progress-box">
                        <div className="archive-progress-text">
                          <span>
                            {PHASE_LABELS[prog.phase] ?? prog.phase} ·{" "}
                            {prog.total > 0 ? `${prog.processed}/${prog.total} (${pct}%)` : "准备中…"}
                          </span>
                          <span>
                            成功 {prog.ok} · 跳过 {prog.skipped} · 失败 {prog.failed} · 分片 #
                            {prog.shardIndex} ({formatBytes(prog.shardBytes)})
                          </span>
                        </div>
                        <div className="root-progress">
                          <span style={{ width: `${pct}%` }} />
                        </div>
                        {prog.currentFile && (
                          <div className="archive-current-file">{prog.currentFile}</div>
                        )}
                      </div>
                    ) : (
                      <div className="archive-root-path">{root.path}</div>
                    )}
                  </div>

                  <div className="archive-root-actions">
                    {building ? (
                      <button
                        className="btn ghost small"
                        onClick={() => onCancelArchive(root.id)}
                      >
                        取消构建
                      </button>
                    ) : (
                      <>
                        <button
                          className="btn primary small"
                          onClick={() =>
                            onBuildArchive(root.id, shardSizeMb, customOutputDir)
                          }
                        >
                          {rootShards.length > 0 ? "重新构建" : "构建压缩库"}
                        </button>
                        {rootShards.length > 0 && (
                          <>
                            <button
                              className="btn ghost small"
                              onClick={() => onRevealArchive(root.id)}
                            >
                              打开目录
                            </button>
                            <button
                              className="btn ghost small"
                              onClick={() => {
                                if (
                                  window.confirm(
                                    `确定删除「${root.displayName}」的所有压缩分片文件吗？`,
                                  )
                                ) {
                                  onDeleteArchive(root.id);
                                }
                              }}
                            >
                              删除
                            </button>
                          </>
                        )}
                      </>
                    )}
                  </div>

                  {showShards && rootShards.length > 0 && (
                    <div className="archive-shard-list">
                      {rootShards.map((s) => (
                        <div className="archive-shard-row" key={s.id}>
                          <span className="mono">{s.fileName}</span>
                          <span>
                            第 {s.shardIndex}/{s.shardTotal} 片 · {s.bookCount} 本 ·{" "}
                            {formatBytes(s.sizeBytes)}
                          </span>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        </div>
      )}

      <div className="toolbar">
        <div className="search-box">
          <SearchIcon width={15} height={15} />
          <input
            value={query}
            placeholder="搜索书名或作者"
            onChange={(event) => setQuery(event.target.value)}
          />
        </div>
        <div className="toolbar-meta">{matches.length} 本</div>
      </div>

      <div className="book-list">
        {matches.map((book) => (
          <div className="book-row" key={book.path}>
            <Cover
              src={book.coverUrl ? `${baseUrl}${book.coverUrl}` : null}
              size={46}
              radius={6}
              alt={book.title}
            />
            <div className="book-row-main">
              <span className="book-row-title">{book.title}</span>
              <span className="book-row-sub">
                {book.author || "未知作者"} · {book.relPath}
              </span>
            </div>
            <span className="format-badge">{book.format.toUpperCase()}</span>
            <span className="book-row-size">{formatBytes(book.size)}</span>
          </div>
        ))}
        {matches.length === 0 && (
          <div className="empty-hint">
            {filtered.length === 0
              ? "该书库为快速扫描或尚未全量索引，可直接上方点击「构建压缩库」打包全部书籍。"
              : "没有匹配的书籍"}
          </div>
        )}
      </div>
    </div>
  );
}
