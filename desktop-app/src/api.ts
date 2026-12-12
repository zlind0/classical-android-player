import { invoke } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";

// Injected by `vite.config.ts` at build time.
declare global {
  const __APP_VERSION__: string;
  const __GIT_COMMIT__: string;
}

export type RootKind = "music" | "audiobook" | "book" | "video";
export type MusicMode = "tag" | "folder";
export type Tab = "music" | "audiobooks" | "books";

export interface RootInfo {
  id: number;
  path: string;
  kind: RootKind;
  musicMode: MusicMode | null;
  fastScan: boolean;
  displayName: string;
  createdAt: number;
  lastScanAt: number | null;
  scanState: string;
  itemCount: number;
}

export interface TrackDto {
  id: string;
  title: string;
  artist: string;
  album: string;
  albumId: string;
  artistId: string;
  durationSec: number;
  trackNumber: number;
  discNumber: number;
  hasArt: boolean;
  mergeTitles: boolean;
  path: string;
  fileName: string;
  size: number;
  fromVideo: boolean;
  rootId: number;
  artUrl: string | null;
  startMs?: number;
  endMs?: number;
  mediaId?: string;
}

export interface AlbumGroup {
  id: string;
  title: string;
  artist: string;
  coverTrackId: string | null;
  durationSec: number;
  tracks: TrackDto[];
}

export interface ArtistGroup {
  id: string;
  name: string;
  trackCount: number;
  albums: AlbumGroup[];
}

export interface MusicLibrary {
  pathOrder: boolean;
  totalTracks: number;
  artists: ArtistGroup[];
}

export interface ChapterDto {
  path: string;
  title: string;
  trackNumber: number;
  durationSec: number;
  size: number;
  fromVideo: boolean;
  audioUrl: string;
  startMs?: number;
  endMs?: number;
}

export interface AudiobookDto {
  id: string;
  rootId: number;
  title: string;
  relPath: string;
  chapterCount: number;
  durationSec: number;
  hasArt: boolean;
  coverUrl: string | null;
  chapters: ChapterDto[];
}

export interface BookDto {
  path: string;
  rootId: number;
  relPath: string;
  title: string;
  author: string;
  size: number;
  format: string;
  hasCover: boolean;
  coverUrl: string | null;
  downloadUrl: string;
}

export interface LibraryStats {
  roots: number;
  tracks: number;
  audiobooks: number;
  chapters: number;
  books: number;
  videos: number;
  videoTracks: number;
  libraryVersion: number;
}

export interface ServerInfo {
  deviceId: string;
  deviceName: string;
  port: number;
  baseUrl: string;
  lanUrl: string;
  startedAt: number;
}

export interface RelaySettings {
  enabled: boolean;
  addr: string;
  serverFingerprint: string;
  hostToken: string;
  readaheadFragments: number;
  maxInflightReads: number;
  snapshotPollSec: number;
}

export interface RelayGrant {
  rootId: number;
  path: string;
}

export interface RelayDevice {
  id: string;
  label: string;
  fingerprint: string;
  createdAt: number;
  grants: RelayGrant[];
}

export interface RelayRoot {
  id: number;
  path: string;
  displayName: string;
  kind: string;
}

export interface RelayPairStart {
  uri: string;
  svg: string;
  label: string;
  expiresAt: number;
}

export interface RelayRemotePairStart {
  code: string;
  label: string;
  expiresAt: number;
}

export interface RelayAgentStatus {
  connected: boolean;
  hostOnline: boolean;
  libVersion: number;
  storeUsed: number;
  storeCap: number;
  sessionId: number;
  keyId: number;
  lastSyncMs: number;
  lastError: string | null;
}

export interface RelayStatus {
  settings: RelaySettings;
  mediaKey: string;
  keyId: number;
  agent: RelayAgentStatus | null;
  devices: RelayDevice[];
  roots: RelayRoot[];
  pairing: { lanHost: string; lanPort: number };
}

export interface FeedRules {
  script: string;
  defaultScript: string;
}

export interface ScanProgress {
  rootId: number;
  rootName: string;
  phase: string;
  scanned: number;
  total: number;
}

export interface ScanSummary {
  rootId: number;
  rootName: string;
  kind: RootKind;
  added: number;
  updated: number;
  removed: number;
  skipped: number;
  durationMs: number;
  errors: string[];
}

export interface ArchiveShardRecord {
  id: string;
  rootId: number;
  groupId: string;
  shardIndex: number;
  shardTotal: number;
  filePath: string;
  fileName: string;
  bookCount: number;
  readableBooks: number;
  sizeBytes: number;
  sha256: string;
  builtAt: number;
}

export interface ArchiveBuildProgress {
  rootId: number;
  rootName: string;
  phase: string;
  processed: number;
  total: number;
  ok: number;
  skipped: number;
  failed: number;
  shardIndex: number;
  shardBytes: number;
  currentFile: string;
}

export interface ArchiveBookError {
  fileName: string;
  filePath: string;
  message: string;
}

export interface ArchiveBuildSummary {
  rootId: number;
  rootName: string;
  groupId: string;
  cancelled: boolean;
  resumed: boolean;
  adoptedBooks: number;
  shards: ArchiveShardRecord[];
  ok: number;
  skipped: number;
  failed: number;
  errors: ArchiveBookError[];
  durationMs: number;
}

export interface ArchiveShardPreview {
  filePath: string;
  fileName: string;
  shardIndex: number;
  shardTotal: number;
  bookCount: number;
  readableBooks: number;
  sizeBytes: number;
  builtAt: number;
}

export interface ArchiveLibraryPreview {
  groupId: string;
  libraryName: string;
  dir: string;
  sourceRootPath: string | null;
  shardCount: number;
  shardTotal: number;
  missingShards: number[];
  bookCount: number;
  readableBooks: number;
  sizeBytes: number;
  builtAt: number;
  shards: ArchiveShardPreview[];
}

export interface ArchiveImportRoot {
  rootId: number;
  displayName: string;
  path: string;
  created: boolean;
  shardCount: number;
  bookCount: number;
  missingShards: number[];
}

export interface ArchiveImportSummary {
  roots: ArchiveImportRoot[];
  importedShards: number;
}

export interface BookPage {
  items: BookDto[];
  total: number;
  offset: number;
  limit: number;
}

export const api = {
  openWebPlayer: () => invoke<void>("open_web_player"),
  getServerInfo: () => invoke<ServerInfo>("get_server_info"),
  listRoots: () => invoke<RootInfo[]>("list_roots"),
  addRoot: (
    path: string,
    kind: RootKind,
    musicMode: MusicMode | null,
    displayName: string | null,
    fastScan: boolean,
  ) => invoke<RootInfo>("add_root", { path, kind, musicMode, displayName, fastScan }),
  updateRoot: (
    id: number,
    displayName: string | null,
    musicMode: MusicMode | null,
    fastScan: boolean | null,
  ) => invoke<RootInfo>("update_root", { id, displayName, musicMode, fastScan }),
  removeRoot: (id: number) => invoke<void>("remove_root", { id }),
  scanRoots: (ids: number[], force = false) => invoke<ScanSummary[]>("scan_roots", { ids, force }),
  musicLibrary: () => invoke<MusicLibrary>("music_library"),
  listAudiobooks: () => invoke<AudiobookDto[]>("list_audiobooks"),
  listBooks: () => invoke<BookDto[]>("list_books"),
  listBooksPage: (rootId: number | null, query: string, offset: number, limit: number) =>
    invoke<BookPage>("list_books_page", { rootId, query, offset, limit }),
  libraryStats: () => invoke<LibraryStats>("library_stats"),
  receiverStatus: () => invoke<{ name: string } | null>("receiver_status"),
  receiverPair: (code: string) => invoke<void>("receiver_pair", { code }),
  receiverConnect: () => invoke<void>("receiver_connect"),
  receiverForget: () => invoke<void>("receiver_forget"),
  receiverBackup: (restore: boolean) => invoke<boolean>("receiver_backup", { restore }),
  relayStatus: () => invoke<RelayStatus>("relay_status"),
  relayApplySettings: (settings: RelaySettings) =>
    invoke<RelayStatus>("relay_apply_settings", { settings }),
  relayApplyBootstrap: (line: string) =>
    invoke<RelayStatus>("relay_apply_bootstrap", { line }),
  relayStartPairing: (label: string) =>
    invoke<RelayPairStart>("relay_start_pairing", { label }),
  relayStartRemotePairing: (label: string, ttlMinutes: number) =>
    invoke<RelayRemotePairStart>("relay_start_remote_pairing", { label, ttlMinutes }),
  relayCancelPairing: () => invoke<void>("relay_cancel_pairing"),
  relayRevokeDevice: (id: string) =>
    invoke<RelayStatus>("relay_revoke_device", { id }),
  relaySetDeviceRoots: (id: string, roots: number[]) =>
    invoke<RelayStatus>("relay_set_device_roots", { id, roots }),
  relayResetIdentity: () => invoke<RelayStatus>("relay_reset_identity"),
  relayResetEncryption: () => invoke<RelayStatus>("relay_reset_encryption"),
  getFeedRules: () => invoke<FeedRules>("get_feed_rules"),
  saveFeedRules: (script: string) => invoke<FeedRules>("save_feed_rules", { script }),
  resetFeedRules: () => invoke<FeedRules>("reset_feed_rules"),
  listEbookArchives: (rootId: number | null = null) =>
    invoke<ArchiveShardRecord[]>("list_ebook_archives", { rootId }),
  previewEbookArchiveDir: (path: string) =>
    invoke<ArchiveLibraryPreview[]>("preview_ebook_archive_dir", { path }),
  importEbookArchiveDir: (path: string, computeSha256: boolean) =>
    invoke<ArchiveImportSummary>("import_ebook_archive_dir", { path, computeSha256 }),
  startBuildEbookArchive: (
    rootId: number,
    shardSizeMb?: number,
    avifQuality?: number,
    outputDir?: string | null,
    resume = true,
  ) =>
    invoke<ArchiveBuildSummary>("start_build_ebook_archive", {
      rootId,
      shardSizeMb: shardSizeMb ?? null,
      avifQuality: avifQuality ?? null,
      outputDir: outputDir ?? null,
      resume,
    }),
  cancelBuildEbookArchive: (rootId: number) =>
    invoke<boolean>("cancel_build_ebook_archive", { rootId }),
  deleteEbookArchives: (rootId: number) =>
    invoke<number>("delete_ebook_archives", { rootId }),
  revealEbookArchiveDir: (rootId: number) =>
    invoke<void>("reveal_ebook_archive_dir", { rootId }),
};

export function onScanProgress(handler: (progress: ScanProgress) => void): Promise<UnlistenFn> {
  return listen<ScanProgress>("scan:progress", (event) => handler(event.payload));
}

export function onScanDone(handler: (summary: ScanSummary) => void): Promise<UnlistenFn> {
  return listen<ScanSummary>("scan:done", (event) => handler(event.payload));
}

export function onArchiveProgress(
  handler: (progress: ArchiveBuildProgress) => void,
): Promise<UnlistenFn> {
  return listen<ArchiveBuildProgress>("archive:progress", (event) => handler(event.payload));
}

export function onArchiveDone(
  handler: (summary: ArchiveBuildSummary) => void,
): Promise<UnlistenFn> {
  return listen<ArchiveBuildSummary>("archive:done", (event) => handler(event.payload));
}

export function formatDuration(seconds: number): string {
  if (!seconds || seconds <= 0) return "--:--";
  const total = Math.round(seconds);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h > 0) return `${h}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  return `${m}:${String(s).padStart(2, "0")}`;
}

export function formatBytes(bytes: number): string {
  if (!bytes) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let value = bytes;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return `${value.toFixed(value >= 10 || unit === 0 ? 0 : 1)} ${units[unit]}`;
}

export const kindLabel: Record<RootKind, string> = {
  music: "音乐",
  audiobook: "有声书",
  book: "书籍",
  video: "视频",
};

export const modeLabel: Record<MusicMode, string> = {
  tag: "ID3 标签",
  folder: "艺人/专辑目录",
};
