import { useEffect, useMemo, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import {
  api,
  formatBytes,
  type ArchiveBookError,
  type ArchiveBuildProgress,
  type ArchiveShardRecord,
  type BookPage,
  type RootInfo,
} from "../api";
import { Cover } from "./Cover";
import { storageKey } from "../branding";
import { ArchiveErrorsDialog } from "./ArchiveErrorsDialog";
import { SearchIcon } from "./Icons";

interface BooksViewProps {
  bookRoots: RootInfo[];
  archives: ArchiveShardRecord[];
  archiveProgress: Record<number, ArchiveBuildProgress>;
  archiveErrors: Record<number, ArchiveBookError[]>;
  buildingRoots: Record<number, boolean>;
  baseUrl: string;
  rootId: number | null;
  refreshKey: number;
  onBuildArchive: (
    rootId: number,
    shardSizeMb: number,
    outputDir: string | null,
    resume: boolean,
  ) => void;
  onCancelArchive: (rootId: number) => void;
  onDeleteArchive: (rootId: number) => void;
  onRevealArchive: (rootId: number) => void;
  onRestoreArchive: () => void;
}

const PHASE_LABELS: Record<string, string> = {
  discover: "扫描文件",
  dictionary: "训练 Zstd 字典",
  building: "解析与压缩",
  finalizing: "封装分片",
};

const OUTPUT_DIR_KEY = storageKey("archiveOutputDir");
const SHARD_SIZE_KEY = storageKey("archiveShardSizeMb");
const PAGE_SIZE_KEY = storageKey("bookPageSize");

const loadNumber = (key: string, fallback: number) => {
  const raw = localStorage.getItem(key);
  if (!raw) return fallback;
  const value = Number(raw);
  return Number.isFinite(value) && value > 0 ? value : fallback;
};

export function BooksView({
  bookRoots,
  archives,
  archiveProgress,
  archiveErrors,
  buildingRoots,
  baseUrl,
  rootId,
  refreshKey,
  onBuildArchive,
  onCancelArchive,
  onDeleteArchive,
  onRevealArchive,
  onRestoreArchive,
}: BooksViewProps) {
  const [query, setQuery] = useState("");
  const [debouncedQuery, setDebouncedQuery] = useState("");
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState<number>(() => loadNumber(PAGE_SIZE_KEY, 100));
  const [pageData, setPageData] = useState<BookPage | null>(null);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [shardSizeMb, setShardSizeMb] = useState<number>(() => loadNumber(SHARD_SIZE_KEY, 1024));
  const [customOutputDir, setCustomOutputDir] = useState<string | null>(() =>
    localStorage.getItem(OUTPUT_DIR_KEY),
  );
  const [showShards, setShowShards] = useState(false);
  const [errorsRootId, setErrorsRootId] = useState<number | null>(null);
  const errorsDialogRoot =
    errorsRootId === null ? null : bookRoots.find((root) => root.id === errorsRootId) ?? null;
  const errorsDialogItems = errorsRootId === null ? [] : archiveErrors[errorsRootId] ?? [];

  const visibleRoots = useMemo(
    () => (rootId === null ? bookRoots : bookRoots.filter((r) => r.id === rootId)),
    [bookRoots, rootId],
  );

  useEffect(() => {
    if (customOutputDir) localStorage.setItem(OUTPUT_DIR_KEY, customOutputDir);
    else localStorage.removeItem(OUTPUT_DIR_KEY);
  }, [customOutputDir]);

  useEffect(() => {
    localStorage.setItem(SHARD_SIZE_KEY, String(shardSizeMb));
  }, [shardSizeMb]);

  useEffect(() => {
    localStorage.setItem(PAGE_SIZE_KEY, String(pageSize));
  }, [pageSize]);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setDebouncedQuery(query.trim());
      setPage(0);
    }, 250);
    return () => window.clearTimeout(timer);
  }, [query]);

  useEffect(() => {
    setPage(0);
  }, [rootId, pageSize]);

  useEffect(() => {
    let alive = true;
    setLoading(true);
    api
      .listBooksPage(rootId, debouncedQuery, page * pageSize, pageSize)
      .then((result) => {
        if (!alive) return;
        setPageData(result);
        setLoadError(null);
      })
      .catch((err) => {
        if (alive) setLoadError(String(err));
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [rootId, debouncedQuery, page, pageSize, refreshKey]);

  const total = pageData?.total ?? 0;
  const pageCount = Math.max(1, Math.ceil(total / pageSize));
  const firstIndex = total === 0 ? 0 : page * pageSize + 1;
  const lastIndex = Math.min(total, (page + 1) * pageSize);
  const items = pageData?.items ?? [];

  useEffect(() => {
    if (page > pageCount - 1) setPage(pageCount - 1);
  }, [page, pageCount]);

  const pickOutputDir = async () => {
    try {
      const selected = await open({
        directory: true,
        multiple: false,
        title: "选择压缩书库输出目录（留空则使用默认位置）",
        defaultPath: customOutputDir ?? undefined,
      });
      if (typeof selected === "string") {
        setCustomOutputDir(selected);
      }
    } catch {
      // ignore dialog cancellation
    }
  };

  return (
    <div className="books-view">
      <div className="archive-panel">
        <div className="archive-panel-head">
          <div>
            <strong>离线压缩书库（.podbooks.db）</strong>
            <span className="archive-panel-sub">
              解析清洗 EPUB/MOBI/AZW3 · Zstd 共享字典压缩 · 400px AVIF 封面 · 随机打散分片（各书库隔离）
            </span>
          </div>
          <div className="archive-controls">
            <button
              className="btn ghost small"
              onClick={onRestoreArchive}
              title="从磁盘上已有的 .podbooks.db 分片恢复压缩书库（换机、重装后使用）"
            >
              还原压缩库
            </button>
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
              {customOutputDir
                ? `输出：${customOutputDir.split(/[\\/]/).filter(Boolean).pop()}`
                : "默认输出目录"}
            </button>
            {customOutputDir && (
              <button className="btn ghost small" onClick={() => setCustomOutputDir(null)}>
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
          {visibleRoots.length === 0 && (
            <div className="archive-root-card">
              <div className="archive-root-info">
                <div className="archive-root-title">
                  <strong>还没有书籍目录</strong>
                </div>
                <div className="archive-root-path">
                  {bookRoots.length === 0
                    ? "若压缩库放在其他磁盘，点击「还原压缩库」选择存放 .podbooks.db 的目录即可直接恢复，无需重新构建。"
                    : "当前筛选的目录不是书籍库，请在左侧选择一个书籍目录。"}
                </div>
              </div>
            </div>
          )}
          {visibleRoots.map((root) => {
            const rootShards = archives.filter((a) => a.rootId === root.id);
            const rootErrors = archiveErrors[root.id] ?? [];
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
                        title={
                          rootShards.length > 0
                            ? "沿用现有分片，跳过已归档书籍，只打包剩余部分"
                            : "构建离线压缩书库"
                        }
                        onClick={() =>
                          onBuildArchive(root.id, shardSizeMb, customOutputDir, true)
                        }
                      >
                        {rootShards.length > 0 ? "继续构建" : "构建压缩库"}
                      </button>
                      {rootShards.length > 0 && (
                        <button
                          className="btn ghost small"
                          title="清空现有分片，从第一本书重新开始"
                          onClick={() => {
                            if (
                              window.confirm(
                                `重新构建「${root.displayName}」会清空现有分片并从零开始，确定吗？`,
                              )
                            ) {
                              onBuildArchive(root.id, shardSizeMb, customOutputDir, false);
                            }
                          }}
                        >
                          重新构建
                        </button>
                      )}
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
                      {rootErrors.length > 0 && (
                        <button
                          className="btn ghost small"
                          onClick={() => setErrorsRootId(root.id)}
                          title="查看本次构建中解析失败的书籍"
                        >
                          查看报错 ({rootErrors.length})
                        </button>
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

      <div className="toolbar">
        <div className="search-box">
          <SearchIcon width={15} height={15} />
          <input
            value={query}
            placeholder="搜索书名或作者"
            onChange={(event) => setQuery(event.target.value)}
          />
        </div>
        <div className="toolbar-meta">
          {loading ? <span className="spinner" /> : null}
          <span>{total} 本</span>
          <label className="archive-select-label">
            每页
            <select value={pageSize} onChange={(event) => setPageSize(Number(event.target.value))}>
              <option value={50}>50</option>
              <option value={100}>100</option>
              <option value={200}>200</option>
              <option value={500}>500</option>
            </select>
          </label>
        </div>
      </div>

      <div className="book-list">
        {items.map((book) => (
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
        {loadError && <div className="form-error">{loadError}</div>}
        {!loadError && items.length === 0 && (
          <div className="empty-hint">
            {loading
              ? "正在加载…"
              : debouncedQuery
                ? "没有匹配的书籍"
                : "该书库为快速扫描或尚未全量索引，可直接上方点击「构建压缩库」打包全部书籍。"}
          </div>
        )}
      </div>

      {total > 0 && (
        <div className="book-pager">
          <span className="pager-info">
            第 {firstIndex}–{lastIndex} 条 / 共 {total} 条
          </span>
          <div className="pager-actions">
            <button
              className="btn ghost small"
              disabled={page === 0}
              onClick={() => setPage(0)}
            >
              首页
            </button>
            <button
              className="btn ghost small"
              disabled={page === 0}
              onClick={() => setPage((current) => Math.max(0, current - 1))}
            >
              上一页
            </button>
            <span className="pager-page">
              {page + 1} / {pageCount}
            </span>
            <button
              className="btn ghost small"
              disabled={page >= pageCount - 1}
              onClick={() => setPage((current) => Math.min(pageCount - 1, current + 1))}
            >
              下一页
            </button>
            <button
              className="btn ghost small"
              disabled={page >= pageCount - 1}
              onClick={() => setPage(pageCount - 1)}
            >
              末页
            </button>
          </div>
        </div>
      )}

      {errorsDialogRoot && (
        <ArchiveErrorsDialog
          rootName={errorsDialogRoot.displayName}
          errors={errorsDialogItems}
          onClose={() => setErrorsRootId(null)}
        />
      )}
    </div>
  );
}
