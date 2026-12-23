import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import {
  api,
  formatBytes,
  kindLabel,
  onArchiveDone,
  onArchiveProgress,
  onScanDone,
  onScanProgress,
  type ArchiveBuildProgress,
  type ArchiveBookError,
  type ArchiveLibraryPreview,
  type ArchiveShardRecord,
  type AudiobookDto,
  type LibraryStats,
  type MusicLibrary,
  type MusicMode,
  type RootInfo,
  type RootKind,
  type ScanProgress,
  type ScanSummary,
  type ServerInfo,
  type Tab,
} from "./api";
import { AddRootDialog } from "./components/AddRootDialog";
import { AudiobooksView } from "./components/AudiobooksView";
import { BooksView } from "./components/BooksView";
import { RestoreArchiveDialog } from "./components/RestoreArchiveDialog";
import { HeadphonesIcon, DiscIcon, BookIcon, RefreshIcon, RulesIcon, ServerIcon } from "./components/Icons";
import { FeedRulesPanel } from "./components/FeedRulesPanel";
import { MusicView } from "./components/MusicView";
import { LlmPanel } from "./components/LlmPanel";
import { RelayPanel } from "./components/RelayPanel";
import { PlayerBar } from "./components/Player";
import { Sidebar } from "./components/Sidebar";
import { currentItem, type PlayItem, type PlayerState } from "./player";
import { storageKey } from "./branding";

const loadTab = (): Tab => {
  const stored = localStorage.getItem(storageKey("tab"));
  return stored === "audiobooks" || stored === "books" ? stored : "music";
};

const loadRoot = (): number | null => {
  const stored = localStorage.getItem(storageKey("rootFilter"));
  if (!stored) return null;
  const value = Number(stored);
  return Number.isFinite(value) ? value : null;
};

export default function App() {
  const [info, setInfo] = useState<ServerInfo | null>(null);
  const [roots, setRoots] = useState<RootInfo[]>([]);
  const [stats, setStats] = useState<LibraryStats | null>(null);
  const [library, setLibrary] = useState<MusicLibrary | null>(null);
  const [audiobooks, setAudiobooks] = useState<AudiobookDto[]>([]);
  const [archives, setArchives] = useState<ArchiveShardRecord[]>([]);
  const [archiveProgress, setArchiveProgress] = useState<Record<number, ArchiveBuildProgress>>({});
  const [archiveErrors, setArchiveErrors] = useState<Record<number, ArchiveBookError[]>>({});
  const [buildingRoots, setBuildingRoots] = useState<Record<number, boolean>>({});
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const [tab, setTab] = useState<Tab>(loadTab);
  const [rootFilter, setRootFilter] = useState<number | null>(loadRoot);

  const [scanning, setScanning] = useState(false);
  const [progress, setProgress] = useState<Record<number, ScanProgress>>({});
  const scanQueue = useRef<Array<{ id: number; force: boolean }>>([]);
  const scanRunning = useRef(false);
  const [toast, setToast] = useState<string | null>(null);

  const [pendingPath, setPendingPath] = useState<string | null>(null);
  const [addBusy, setAddBusy] = useState(false);
  const [addError, setAddError] = useState<string | null>(null);

  const [restorePreview, setRestorePreview] = useState<{
    dir: string;
    libraries: ArchiveLibraryPreview[];
  } | null>(null);
  const [restoreBusy, setRestoreBusy] = useState(false);
  const [restoreError, setRestoreError] = useState<string | null>(null);
  const [restoreSha, setRestoreSha] = useState<boolean>(
    () => localStorage.getItem(storageKey("archiveComputeSha")) === "1",
  );

  const [player, setPlayer] = useState<PlayerState | null>(null);
  const [showLlm, setShowLlm] = useState(false);
  const [showRelay, setShowRelay] = useState(false);
  const [showFeedRules, setShowFeedRules] = useState(false);
  const [playToken, setPlayToken] = useState(0);

  const showToast = useCallback((message: string) => setToast(message), []);

  const refresh = useCallback(async () => {
    try {
      const [nextRoots, nextStats, nextLibrary, nextAudiobooks, nextArchives] =
        await Promise.all([
          api.listRoots(),
          api.libraryStats(),
          api.musicLibrary(),
          api.listAudiobooks(),
          api.listEbookArchives(),
        ]);
      setRoots(nextRoots);
      setStats(nextStats);
      setLibrary(nextLibrary);
      setAudiobooks(nextAudiobooks);
      setArchives(nextArchives);
      setError(null);
    } catch (err) {
      setError(String(err));
    } finally {
      setLoaded(true);
    }
  }, []);

  useEffect(() => {
    api.getServerInfo().then(setInfo).catch((err) => setError(String(err)));
    refresh();
  }, [refresh]);

  useEffect(() => {
    localStorage.setItem(storageKey("tab"), tab);
  }, [tab]);
  useEffect(() => {
    localStorage.setItem(storageKey("rootFilter"), rootFilter === null ? "" : String(rootFilter));
  }, [rootFilter]);
  useEffect(() => {
    localStorage.setItem(storageKey("archiveComputeSha"), restoreSha ? "1" : "0");
  }, [restoreSha]);

  useEffect(() => {
    if (rootFilter !== null && loaded && !roots.some((root) => root.id === rootFilter)) {
      setRootFilter(null);
    }
  }, [roots, rootFilter, loaded]);

  useEffect(() => {
    let alive = true;
    const unlisteners: Array<() => void> = [];
    onScanProgress((value) => {
      if (!alive) return;
      setProgress((current) => ({ ...current, [value.rootId]: value }));
    }).then((unlisten) => {
      if (alive) unlisteners.push(unlisten);
      else unlisten();
    });
    onScanDone((summary) => {
      if (!alive) return;
      const parts = [`${summary.rootName}：新增 ${summary.added}`];
      if (summary.updated) parts.push(`更新 ${summary.updated}`);
      if (summary.removed) parts.push(`移除 ${summary.removed}`);
      if (summary.errors.length) parts.push(`错误 ${summary.errors.length}`);
      showToast(`${kindLabel[summary.kind]}扫描完成 · ${parts.join(" · ")}`);
    }).then((unlisten) => {
      if (alive) unlisteners.push(unlisten);
      else unlisten();
    });
    onArchiveProgress((value) => {
      if (!alive) return;
      setArchiveProgress((current) => ({ ...current, [value.rootId]: value }));
    }).then((unlisten) => {
      if (alive) unlisteners.push(unlisten);
      else unlisten();
    });
    onArchiveDone((summary) => {
      if (!alive) return;
      setBuildingRoots((current) => {
        const next = { ...current };
        delete next[summary.rootId];
        return next;
      });
      setArchiveProgress((current) => {
        const next = { ...current };
        delete next[summary.rootId];
        return next;
      });
      setArchiveErrors((current) => {
        const next = { ...current };
        if (summary.errors.length > 0) next[summary.rootId] = summary.errors;
        else delete next[summary.rootId];
        return next;
      });
      if (summary.cancelled) {
        showToast(
          `${summary.rootName}：已暂停压缩书库构建，进度已保留，可再次「继续构建」`,
        );
      } else {
        const totalSize = summary.shards.reduce((s, x) => s + x.sizeBytes, 0);
        const failedPart = summary.failed > 0 ? ` · 失败 ${summary.failed}` : "";
        if (summary.resumed) {
          const added = Math.max(0, summary.ok - summary.adoptedBooks);
          const addedPart = added > 0 ? ` · 新增 ${added} 本` : " · 无需新增";
          showToast(
            `${summary.rootName}：续建完成（${summary.shards.length} 片 · 共 ${summary.ok} 本${addedPart}${failedPart} · ${formatBytes(totalSize)}）`,
          );
        } else {
          showToast(
            `${summary.rootName}：压缩书库构建完成（${summary.shards.length} 片 · ${summary.ok} 本${failedPart} · ${formatBytes(totalSize)}）`,
          );
        }
      }
      refresh();
    }).then((unlisten) => {
      if (alive) unlisteners.push(unlisten);
      else unlisten();
    });
    return () => {
      alive = false;
      unlisteners.forEach((unlisten) => unlisten());
    };
  }, []);

  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(null), 5000);
    return () => window.clearTimeout(timer);
  }, [toast]);

  const startScan = useCallback(
    async (ids: number[], force = false) => {
      if (ids.length === 0) return;
      // A scan request that arrives while another scan is running is queued
      // instead of dropped: adding a folder while a big scan is in flight must
      // still index the new folder once the running one finishes.
      for (const id of ids) {
        const existing = scanQueue.current.find((entry) => entry.id === id);
        if (existing) {
          existing.force = existing.force || force;
        } else {
          scanQueue.current.push({ id, force });
        }
      }
      if (scanRunning.current) return;
      scanRunning.current = true;
      setScanning(true);
      try {
        while (scanQueue.current.length > 0) {
          const batchForce = scanQueue.current[0].force;
          const batchIds: number[] = [];
          while (scanQueue.current.length > 0 && scanQueue.current[0].force === batchForce) {
            batchIds.push(scanQueue.current.shift()!.id);
          }
          setError(null);
          const summaries: ScanSummary[] = await api.scanRoots(batchIds, batchForce);
          const totalErrors = summaries.reduce((sum, summary) => sum + summary.errors.length, 0);
          if (totalErrors > 0) {
            setError(summaries.flatMap((summary) => summary.errors).slice(0, 5).join("\n"));
          }
          await refresh();
        }
      } catch (err) {
        scanQueue.current = [];
        setError(String(err));
      } finally {
        scanRunning.current = false;
        setScanning(false);
        setProgress({});
      }
    },
    [refresh],
  );

  const pickFolder = async () => {
    setAddError(null);
    try {
      const selected = await open({
        directory: true,
        multiple: false,
        title: "选择要共享的文件夹",
      });
      if (typeof selected === "string") {
        setPendingPath(selected);
      }
    } catch (err) {
      setError(String(err));
    }
  };

  const submitRoot = async (kind: RootKind, mode: MusicMode | null, name: string, fastScan: boolean) => {
    if (!pendingPath) return;
    setAddBusy(true);
    setAddError(null);
    try {
      const root = await api.addRoot(pendingPath, kind, mode, name, fastScan);
      setPendingPath(null);
      await refresh();
      showToast(`已添加「${root.displayName}」，开始扫描…`);
      await startScan([root.id]);
    } catch (err) {
      setAddError(String(err));
    } finally {
      setAddBusy(false);
    }
  };

  const toggleFastScan = async (root: RootInfo) => {
    if (root.fastScan) return;
    try {
      await api.updateRoot(root.id, null, null, true);
      await refresh();
      showToast(`「${root.displayName}」已开启快速扫描，此模式不可撤销`);
    } catch (err) {
      setError(String(err));
    }
  };

  const removeRoot = async (id: number) => {
    try {
      await api.removeRoot(id);
      if (rootFilter === id) setRootFilter(null);
      setArchiveErrors((current) => {
        if (!(id in current)) return current;
        const next = { ...current };
        delete next[id];
        return next;
      });
      await refresh();
    } catch (err) {
      setError(String(err));
    }
  };

  const buildArchive = async (
    rootId: number,
    shardSizeMb: number,
    outputDir: string | null,
    resume: boolean,
  ) => {
    setBuildingRoots((current) => ({ ...current, [rootId]: true }));
    setArchiveErrors((current) => {
      if (!(rootId in current)) return current;
      const next = { ...current };
      delete next[rootId];
      return next;
    });
    setError(null);
    try {
      await api.startBuildEbookArchive(rootId, shardSizeMb, undefined, outputDir, resume);
    } catch (err) {
      setBuildingRoots((current) => {
        const next = { ...current };
        delete next[rootId];
        return next;
      });
      setError(String(err));
    }
  };

  const cancelArchive = async (rootId: number) => {
    try {
      await api.cancelBuildEbookArchive(rootId);
    } catch (err) {
      setError(String(err));
    }
  };

  const deleteArchive = async (rootId: number) => {
    try {
      await api.deleteEbookArchives(rootId);
      showToast("已删除离线压缩分片");
      await refresh();
    } catch (err) {
      setError(String(err));
    }
  };

  const revealArchive = async (rootId: number) => {
    try {
      await api.revealEbookArchiveDir(rootId);
    } catch (err) {
      setError(String(err));
    }
  };

  const pickRestoreArchive = async () => {
    setRestoreError(null);
    try {
      const selected = await open({
        directory: true,
        multiple: false,
        title: "选择存放 .podbooks.db 压缩分片的目录",
        defaultPath: localStorage.getItem(storageKey("archiveRestoreDir")) ?? undefined,
      });
      if (typeof selected !== "string") return;
      localStorage.setItem(storageKey("archiveRestoreDir"), selected);
      const libraries = await api.previewEbookArchiveDir(selected);
      setRestorePreview({ dir: selected, libraries });
    } catch (err) {
      setError(String(err));
    }
  };

  const confirmRestoreArchive = async () => {
    if (!restorePreview) return;
    setRestoreBusy(true);
    setRestoreError(null);
    try {
      const summary = await api.importEbookArchiveDir(restorePreview.dir, restoreSha);
      setRestorePreview(null);
      await refresh();
      const missing = summary.roots.reduce((sum, root) => sum + root.missingShards.length, 0);
      showToast(
        `已还原 ${summary.roots.length} 个压缩书库 · ${summary.importedShards} 个分片` +
          (missing ? ` · ${missing} 个分片缺失` : ""),
      );
    } catch (err) {
      setRestoreError(String(err));
    } finally {
      setRestoreBusy(false);
    }
  };

  const play = (queue: PlayItem[], index: number) => {
    setPlayer({ queue, index });
    setPlayToken((token) => token + 1);
  };

  const item = currentItem(player);

  const total = useMemo(() => {
    const values = Object.values(progress);
    return values.reduce(
      (acc, value) => ({ scanned: acc.scanned + value.scanned, total: acc.total + value.total }),
      { scanned: 0, total: 0 },
    );
  }, [progress]);

  const tabCounts = {
    music: stats?.tracks ?? 0,
    audiobooks: stats?.audiobooks ?? 0,
    books: stats?.books ?? 0,
  };

  return (
    <div className={`app ${item ? "with-player" : ""}`}>
      <Sidebar
        roots={roots}
        stats={stats}
        info={info}
        selectedRootId={rootFilter}
        progress={progress}
        scanning={scanning}
        onSelectRoot={setRootFilter}
        onAdd={pickFolder}
        onScan={(ids) => startScan(ids)}
        onRemove={removeRoot}
        onToggleFastScan={toggleFastScan}
      />

      <main className="main">
        <header className="topbar">
          <nav className="tabs">
            <button className={tab === "music" ? "active" : ""} onClick={() => setTab("music")}>
              <DiscIcon width={16} height={16} />
              音乐
              <span className="tab-count">{tabCounts.music}</span>
            </button>
            <button className={tab === "audiobooks" ? "active" : ""} onClick={() => setTab("audiobooks")}>
              <HeadphonesIcon width={16} height={16} />
              有声书
              <span className="tab-count">{tabCounts.audiobooks}</span>
            </button>
            <button className={tab === "books" ? "active" : ""} onClick={() => setTab("books")}>
              <BookIcon width={16} height={16} />
              书籍
              <span className="tab-count">{tabCounts.books}</span>
            </button>
          </nav>

          <div className="topbar-right">
            <button className="btn ghost small" onClick={() => api.openWebPlayer().catch((err) => setError(String(err)))}>
              <DiscIcon width={15} height={15} /> 返回播放器
            </button>
            {scanning && (
              <span className="scan-status">
                <span className="spinner" />
                扫描中 {total.total > 0 ? `${Math.min(total.scanned, total.total)} / ${total.total}` : "…"}
              </span>
            )}
            <button className="btn ghost small" onClick={() => setShowFeedRules(true)}>
              <RulesIcon width={15} height={15} /> 随机规则
            </button>
            <button className="btn ghost small" onClick={() => setShowLlm(true)}>LLM 设置</button>
            <button className="btn ghost small" onClick={() => setShowRelay(true)}>
              <ServerIcon width={15} height={15} /> 公网中继
            </button>
            <button
              className="btn ghost small"
              disabled={scanning || roots.length === 0}
              onClick={() => startScan(roots.map((root) => root.id))}
            >
              <RefreshIcon width={15} height={15} /> 扫描全部
            </button>
            <button
              className="btn ghost small"
              disabled={scanning || roots.length === 0}
              onClick={() => {
                if (window.confirm("深度重扫会清空当前媒体库索引并从头重新扫描所有目录，确定继续吗？")) {
                  startScan(roots.map((root) => root.id), true);
                }
              }}
            >
              <RefreshIcon width={15} height={15} /> 深度重扫
            </button>
          </div>
        </header>

        {error && (
          <div className="banner error" onClick={() => setError(null)}>
            <span>{error}</span>
            <span className="banner-close">×</span>
          </div>
        )}

        <div className="content">
          {!loaded ? (
            <div className="empty-state"><h3>正在加载资料库…</h3></div>
          ) : tab === "music" ? (
            library ? (
              <MusicView library={library} baseUrl={info?.baseUrl ?? ""} rootId={rootFilter} onPlay={play} />
            ) : null
          ) : tab === "audiobooks" ? (
            <AudiobooksView
              books={audiobooks}
              baseUrl={info?.baseUrl ?? ""}
              rootId={rootFilter}
              onPlay={play}
            />
          ) : (
            <BooksView
              bookRoots={roots.filter((r) => r.kind === "book")}
              archives={archives}
              archiveProgress={archiveProgress}
              archiveErrors={archiveErrors}
              buildingRoots={buildingRoots}
              baseUrl={info?.baseUrl ?? ""}
              rootId={rootFilter}
              refreshKey={stats?.libraryVersion ?? 0}
              onBuildArchive={buildArchive}
              onCancelArchive={cancelArchive}
              onDeleteArchive={deleteArchive}
              onRevealArchive={revealArchive}
              onRestoreArchive={pickRestoreArchive}
            />
          )}
        </div>

        {item && player && (
          <PlayerBar
            key={`${item.key}-${playToken}`}
            item={item}
            baseUrl={info?.baseUrl ?? ""}
            hasPrev={player.index > 0}
            hasNext={player.index < player.queue.length - 1}
            onPrev={() => setPlayer({ ...player, index: Math.max(0, player.index - 1) })}
            onNext={() =>
              setPlayer({ ...player, index: Math.min(player.queue.length - 1, player.index + 1) })
            }
          />
        )}
      </main>

      {showLlm && <LlmPanel onClose={() => setShowLlm(false)} onToast={showToast} />}
      {showRelay && (
        <RelayPanel onClose={() => setShowRelay(false)} onToast={showToast} />
      )}

      {showFeedRules && (
        <FeedRulesPanel onClose={() => setShowFeedRules(false)} onToast={showToast} />
      )}

      {pendingPath && (
        <AddRootDialog
          path={pendingPath}
          busy={addBusy}
          error={addError}
          onCancel={() => {
            if (!addBusy) {
              setPendingPath(null);
              setAddError(null);
            }
          }}
          onSubmit={submitRoot}
        />
      )}

      {restorePreview && (
        <RestoreArchiveDialog
          dir={restorePreview.dir}
          libraries={restorePreview.libraries}
          busy={restoreBusy}
          error={restoreError}
          computeSha256={restoreSha}
          onToggleSha={setRestoreSha}
          onCancel={() => {
            if (!restoreBusy) {
              setRestorePreview(null);
              setRestoreError(null);
            }
          }}
          onConfirm={confirmRestoreArchive}
        />
      )}

      {toast && <div className="toast">{toast}</div>}
    </div>
  );
}
