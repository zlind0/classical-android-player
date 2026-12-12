/// Single source of truth for the product name inside the web player bundle.
export const appName = "iTunes";

const storageName = appName.toLowerCase();
const storageKey = `${storageName}.player`;
// Keys written before the rename; read as a fallback so saved preferences
// survive the name change.
const legacyStateKey = "nostalgiaPod.player";
const columns = [
  ["selected", "勾选", 48], ["discNumber", "碟号", 54], ["trackNumber", "#", 48], ["title", "曲名", 264],
  ["durationSec", "时间", 75], ["artist", "艺人", 140], ["album", "专辑", 154],
  ["genre", "流派", 88], ["year", "年份", 76],
  ["playCount", "播放次数", 86], ["addedAt", "添加日期", 116],
];
export const columnDefinitions = columns;
export const albumCoverSize = { min: 100, max: 300, default: 224 };
const optionalColumns = new Set(["year", "addedAt"]);
const record = (value) => value !== null && typeof value === "object" && !Array.isArray(value);
const clamp = (value, min, max, fallback) =>
  Number.isFinite(value) ? Math.min(max, Math.max(min, value)) : fallback;

export function defaultPreferences() {
  return decodePreferences({});
}

function decodePreferences(prefs) {
  const preferences = {
    albumCoverSize: clamp(prefs.albumCoverSize, albumCoverSize.min, albumCoverSize.max, albumCoverSize.default),
    volume: clamp(prefs.volume, 0, 1, 0.8),
    shuffle: prefs.shuffle === true,
    repeat: ["off", "all", "one"].includes(prefs.repeat) ? prefs.repeat : "off",
    remaining: prefs.remaining === true,
    translation: prefs.translation === true,
    translationLanguage: typeof prefs.translationLanguage === "string"
      ? prefs.translationLanguage.trim().slice(0, 35) || "简体中文" : "简体中文",
    introAlways: prefs.introAlways === true,
    widths: {},
    hidden: Array.isArray(prefs.hidden)
      ? [...new Set(prefs.hidden.filter((key) => key !== "title" && columns.some(([column]) => column === key)))]
      : [...optionalColumns],
  };
  for (const [key] of columns) {
    const width = prefs.widths?.[key];
    if (Number.isFinite(width)) preferences.widths[key] = clamp(width, 48, 900, 0);
  }
  return preferences;
}

function decodeState(raw) {
  if (!record(raw) || raw.version !== 1) throw new Error("无法识别的播放器状态");
  const prefs = decodePreferences(record(raw.prefs) ? raw.prefs : {});
  const playlists = [];
  const ids = new Set();
  for (const list of Array.isArray(raw.playlists) ? raw.playlists : []) {
    if (!record(list) || typeof list.id !== "string" || !list.id || ids.has(list.id) ||
        typeof list.name !== "string" || !list.name.trim()) throw new Error("保存的歌单无效");
    ids.add(list.id);
    const name = list.name.trim().slice(0, 100);
    if (list.smart) {
      const rules = record(list.rules) ? list.rules : {};
      playlists.push({ id: list.id, name, smart: true, rules: {
        plays: clamp(rules.plays, 0, Number.MAX_SAFE_INTEGER, null),
        year: clamp(rules.year, 1, 9999, null),
        genre: typeof rules.genre === "string" ? rules.genre.trim().slice(0, 100) : "",
      } });
    } else {
      if (!Array.isArray(list.tracks)) throw new Error("保存的曲目清单无效");
      const tracks = list.tracks.map((ref) => {
        if (!record(ref) || typeof ref.device !== "string" || typeof ref.key !== "string" ||
            typeof ref.title !== "string" || typeof ref.host !== "string") throw new Error("保存的曲目引用无效");
        return { device: ref.device, key: ref.key, title: ref.title, host: ref.host,
          artist: typeof ref.artist === "string" ? ref.artist : "",
          album: typeof ref.album === "string" ? ref.album : "" };
      });
      playlists.push({ id: list.id, name, smart: false, tracks });
    }
  }
  const stats = Object.fromEntries(Object.entries(record(raw.stats) ? raw.stats : {})
    .filter(([, value]) => record(value))
    .map(([key, value]) => [key, {
      plays: Math.floor(clamp(value.plays, 0, Number.MAX_SAFE_INTEGER, 0)),
    }]));
  return { version: 1, prefs, playlists, stats };
}

export function loadState() {
  let saved;
  try { saved = JSON.parse(localStorage.getItem(storageKey) ?? localStorage.getItem(legacyStateKey)); }
  catch { /* Use defaults when the stored data is unavailable. */ }
  try { return decodeState(saved || { version: 1 }); }
  catch { return decodeState({ version: 1 }); }
}

export function saveState(state) {
  localStorage.setItem(storageKey, JSON.stringify(state));
}


const sessionKey = `${storageName}.player-session`;
const legacySessionKey = "nostalgiaPod.player-session";
const targets = new Set(["trackNumber", "discNumber", "title", "durationSec", "artist", "album",
  "genre", "year", "playCount", "addedAt"]);

const text = (value) => typeof value === "string" ? value : "";
const offset = (value) => clamp(value, 0, Number.MAX_SAFE_INTEGER, 0);
function decodeBook(book) {
  if (!record(book) || !text(book.path)) return null;
  return {
    path: book.path, title: text(book.title), author: text(book.author), hasCover: book.hasCover === true,
    device: text(book.device), host: text(book.host),
  };
}

export function decodeView(raw = {}) {
  const sorts = (value) => Array.isArray(value) ? value.filter((rule) =>
    record(rule) && targets.has(rule.key) && [1, -1].includes(rule.direction)) : [];
  return {
    host: text(raw.host), device: text(raw.device),
    view: ["music", "audiobooks", "books", "shelf"].includes(raw.view) ? raw.view : "music",
    libraryView: ["artists", "albums", "genres", "recent", "songs", "playlist"].includes(raw.libraryView) ? raw.libraryView : "artists",
    artist: text(raw.artist), album: text(raw.album), artistSearch: text(raw.artistSearch),
    playlist: text(raw.playlist), search: text(raw.search), genre: text(raw.genre),
    audiobook: text(raw.audiobook), bookRoot: text(raw.bookRoot), focused: text(raw.focused),
    bookItems: Array.isArray(raw.bookItems) ? raw.bookItems.slice(0, 300).map(decodeBook).filter(Boolean) : null,
    reading: decodeBook(raw.reading),
    albumPage: Math.floor(offset(raw.albumPage)),
    page: Math.floor(offset(raw.page)), top: offset(raw.top), left: offset(raw.left),
    artistScroll: offset(raw.artistScroll), albumScroll: offset(raw.albumScroll), sidebar: offset(raw.sidebar),
    selected: Array.isArray(raw.selected) ? raw.selected
      .filter((item) => Array.isArray(item) && typeof item[0] === "string") : [],
    sorts: sorts(raw.sorts), albumSorts: sorts(raw.albumSorts),
  };
}

export function decodeSession(raw) {
  if (!record(raw)) return null;
  const playback = record(raw.playback) && record(raw.playback.current) && Array.isArray(raw.playback.sources)
    && Array.isArray(raw.playback.queue) && Array.isArray(raw.playback.order) ? raw.playback : null;
  const history = [];
  for (const entry of Array.isArray(raw.history) ? raw.history : []) {
    const book = decodeBook(entry);
    if (!book || !book.device) continue;
    const point = record(entry.point) ? entry.point : {};
    history.push({ ...book, point: {
      chapter: Math.floor(offset(point.chapter)), fraction: clamp(point.fraction, 0, 1, 0),
      anchor: text(point.anchor), end: point.end === true,
      nodes: Array.isArray(point.nodes) && point.nodes.every(Number.isSafeInteger) ? point.nodes : [],
      offset: Math.floor(offset(point.offset)),
    } });
  }
  return {
    ...decodeView(raw), playback, history,
    tabs: Array.isArray(raw.tabs) ? raw.tabs.filter(record).map(decodeView) : [],
    groups: Array.isArray(raw.groups) ? raw.groups.filter((value) => typeof value === "boolean") : [],
  };
}

export function loadSession() {
  try { return decodeSession(JSON.parse(localStorage.getItem(sessionKey) ?? localStorage.getItem(legacySessionKey))); }
  catch { return null; }
}

export function saveSession(session) {
  if (session) localStorage.setItem(sessionKey, JSON.stringify(session));
  else localStorage.removeItem(sessionKey);
}
