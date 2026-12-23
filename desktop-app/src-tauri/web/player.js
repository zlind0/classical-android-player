import { indexWorks, workOf, titleParts } from "./works.js";
import { openReader, closeReader } from "./reader.js";
import { albumCoverSize, appName, columnDefinitions, defaultPreferences, decodeView, loadSession, loadState, saveSession, saveState } from "./player-state.js";

document.title = appName;

const $ = (id) => document.getElementById(id);
const audio = $("audio");
const pageSize = 300;
const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
let library = { music: [] };
let peer = "";
let view = "music";
let bookRequest;
let bookItems = null;
let bookTimer;
let request;
let queue = [];
let playing = -1;
let visible = [];
let page = 0;
let sorts = [];
let state = loadState();
let libraryView = "artists";
let selectedArtist = "";
let selectedAlbum = "";
let artistChoices = [];
const albumSorts = [];
let activePlaylist = "";
let focusedKey = "";
let artistScroll = 0;
let artistSearch = "";
let albumScroll = 0;
let albumPage = 0;
let recentInferred = false;
let dragging = [];
let playOrder = [];
let completed = false;
let playlistDraft;
const selection = new Map();
const deviceLibraries = new Map();
let discoveredPeers = [];

function persist() {
  try { saveState(state); return true; }
  catch { $("status").textContent = "无法保存播放器状态"; return false; }
}

function clock(seconds) {
  const value = Math.max(0, Math.floor(seconds || 0));
  const hours = Math.floor(value / 3600);
  const minutes = Math.floor(value / 60) % 60;
  const part = String(value % 60).padStart(2, "0");
  return hours ? `${hours}:${String(minutes).padStart(2, "0")}:${part}` : `${minutes}:${part}`;
}

async function fetchOk(url, options) {
  const response = await fetch(url, options);
  if (!response.ok) throw new Error((await response.text()).slice(0, 300) || `HTTP ${response.status}`);
  return response;
}

function post(url, data, signal) {
  return fetchOk(url, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(data),
    signal,
  });
}

function resourceUrl(resource, host, values = {}) {
  const params = new URLSearchParams(values);
  if (host) {
    params.set("peer", host);
    const route = host.startsWith("relay:") ? "receiver" : "peer";
    return `/player/${route}/${resource}?${params}`;
  }
  const paths = {
    library: "/library/all", music: "/media/music", art: "/media/songart",
    audiobook: "/media/audiobook", ebook: "/media/ebook", "book-cover": "/media/book-cover",
    "book-search": "/library/ebook/search", "book-random": "/library/ebook/random",
  };
  return `${paths[resource]}?${params}`;
}

function mediaUrl(resource, host, id) {
  return resourceUrl(resource, host, { id });
}

function identify(track, device, host) {
  const identity = track.path ? [track.path, track.startMs || 0] : [track.id];
  return { ...track, addedAt: track.addedAt || (track.dateAddedSec || 0) * 1000, device, host, key: JSON.stringify([device, identity]) };
}

// A scoped relay library may expose fewer folders than the same LAN host.
function sourceId(snapshot, host) {
  return host?.startsWith("relay:") ? host : snapshot.deviceId || host || "local";
}

function cacheLibrary(snapshot, host) {
  const device = sourceId(snapshot, host);
  snapshot.music = snapshot.music.map((track) => identify(track, device, host));
  indexWorks(snapshot, compareAlbumTracks);
  snapshot.chapters = (snapshot.audiobooks || []).flatMap((book) => (book.chapters || []).map((chapter, index) =>
    identify({
      ...chapter, id: JSON.stringify([book.id, index]), albumId: book.id, album: book.title,
      artist: "", audiobook: true,
    }, device, host)));
  const tracks = new Map([...snapshot.music, ...snapshot.chapters].map((track) => [track.key, track]));
  const byId = new Map([...tracks.values()].map((track) => [track.id, track]));
  const albumCovers = new Map();
  for (const track of snapshot.music) {
    const album = trackAlbum(track);
    if (track.hasArt && !albumCovers.has(album)) albumCovers.set(album, track);
  }
  deviceLibraries.set(device, { tracks, byId, host, albumCovers });
  return device;
}

function currentTracks() {
  return view === "music" ? library.music : library.chapters || [];
}

function trackArtist(track) { return track.artistId || track.artist || ""; }
function trackAlbum(track) { return track.albumId || JSON.stringify([track.artist, track.album]); }

function options(element, items, defaultName, selected = element.value) {
  const entries = [...items].sort((a, b) => collator.compare(a[1], b[1]));
  element.replaceChildren(new Option(defaultName, ""), ...entries.map(([value, label]) => new Option(label, value)));
  element.value = items.has(selected) ? selected : "";
}

function refsForPlaylist(list) {
  if (!list.smart) {
    return list.tracks.map((ref) => deviceLibraries.get(ref.device)?.tracks.get(ref.key) || { ...ref, unavailable: true });
  }
  const { plays, year, genre } = list.rules;
  return library.music.filter((track) => (plays === null || trackValue(track, "playCount") > plays) &&
    (year === null || track.year === year) && (!genre || collator.compare(track.genre || "", genre) === 0));
}

function trackValue(track, key) {
  const stats = state.stats[track.key] || {};
  if (key === "playCount") return (track.playCount || 0) + (stats.plays || 0);
  return track[key];
}

function trackReference(track) {
  const { device, key, title, artist, album, host } = track;
  return { device, key, title: title || "未命名曲目", artist, album, host };
}

const tabs = new Map();
const recentBooks = new Map();
let reading = null;
let bookScroll = 0;

function isBookView() { return view === "books" || view === "shelf"; }

function tabKey(tab) {
  return JSON.stringify([tab.device, tab.view, tab.libraryView, tab.playlist]);
}

// Insertion order also records the last active tab for each media source.
function rememberTab(tab) {
  const key = tabKey(tab);
  tabs.delete(key);
  tabs.set(key, tab);
}

function selectView(next, playlist = "") {
  const media = ["audiobooks", "books", "shelf"].includes(next);
  if (media && view === next) {
    closeReader();
    return;
  }
  const target = decodeView({ device: viewingDevice, view: media ? next : "music",
    libraryView: media ? "songs" : next, playlist });
  rememberTab(viewCheckpoint());
  restoreView(tabs.get(tabKey(target)) || target);
}

function filter(saved) {
  page = saved?.page || 0;
  const words = $("search").value.trim().toLocaleLowerCase().split(/\s+/).filter(Boolean);
  const list = state.playlists.find((entry) => entry.id === activePlaylist);
  const all = list ? refsForPlaylist(list) : currentTracks();
  const hits = all.filter((track) => {
    const text = [track.title, track.artist, track.album, track.genre, track.year].join(" ").toLocaleLowerCase();
    return words.every((word) => text.includes(word));
  });
  if (libraryView === "artists") {
    const artists = new Map(hits.filter(trackArtist).map((track) => [trackArtist(track), track.artist || "未知艺人"]));
    artistChoices = [...artists].sort((a, b) => collator.compare(a[1], b[1]));
  }
  const byArtist = hits.filter((track) => !selectedArtist || trackArtist(track) === selectedArtist);
  options($("genre"), new Map(byArtist.filter((track) => track.genre).map((track) => [track.genre, track.genre])), "所有流派", saved?.genre);
  const genre = libraryView === "genres" ? $("genre").value : "";
  const byGenre = byArtist.filter((track) => !genre || track.genre === genre);
  if (view === "audiobooks") {
    options($("audiobook-filter"), new Map(byGenre.map((track) => [trackAlbum(track), track.album || "未知有声书"])), "所有有声书", saved?.audiobook);
  }
  const album = view === "audiobooks" ? $("audiobook-filter").value : selectedAlbum;
  visible = byGenre.filter((track) => !album || trackAlbum(track) === album);
  recentInferred = false;
  if (libraryView === "recent") {
    const dated = visible.filter((track) => track.addedAt > 0);
    recentInferred = !dated.length && visible.length > 0 && visible.every((track) => /^\d+$/.test(track.id || ""));
    if (!recentInferred) visible = dated;
  }
  const orderBy = activeSorts();
  if (orderBy.length) {
    visible.sort((a, b) => {
      for (const { key, direction } of orderBy) {
        const first = trackValue(a, key);
        const second = trackValue(b, key);
        const order = typeof first === "number" || typeof second === "number"
          ? (first || 0) - (second || 0) : collator.compare(first || "", second || "");
        if (order) return order * direction;
      }
      return 0;
    });
  } else if (libraryView === "recent") {
    visible.sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0) || collator.compare(b.id || "", a.id || ""));
  } else if (album && !list) {
    visible.sort((a, b) => compareAlbumTracks(a, b, view === "music" && library.musicPathOrder));
  }
  $("album-info").hidden = !album || !visible.length;
  const featured = visible[0] || byGenre.find((track) => trackAlbum(track) === album);
  translateLabel($("album-title"), featured?.album || "未知专辑");
  translateLabel($("album-artist"), featured?.artist || "");
  setAlbumCover($("art"), album ? featured : null);
  render();
}

function activeSorts() { return selectedAlbum ? albumSorts : sorts; }

function pruneSorts() {
  const visibleRule = (rule) => !state.prefs.hidden.includes(rule.key);
  sorts = sorts.filter(visibleRule);
  albumSorts.splice(0, albumSorts.length, ...albumSorts.filter(visibleRule));
}

function compareAlbumTracks(first, second, pathFirst) {
  const compareText = (a, b) => {
    const left = (a || "").toLowerCase();
    const right = (b || "").toLowerCase();
    return left === right ? 0 : left < right ? -1 : 1;
  };
  const byNumber = (a, b) => (a || Number.MAX_SAFE_INTEGER) - (b || Number.MAX_SAFE_INTEGER);
  const byStart = (first.startMs || 0) - (second.startMs || 0);
  if (pathFirst) {
    return compareText(first.path, second.path) || byStart || byNumber(first.trackNumber, second.trackNumber);
  }
  const fileName = (track) => (track.path || "").split(/[\\/]/).at(-1);
  return byNumber(first.discNumber, second.discNumber) || byNumber(first.trackNumber, second.trackNumber) ||
    byStart || compareText(first.title, second.title) || compareText(fileName(first), fileName(second));
}

function coverUrl(track) {
  if (!track?.hasArt) return "";
  return mediaUrl("art", track.host, track.host ? track.mediaId || track.id : track.id);
}

function setCover(image, track) {
  const url = coverUrl(track);
  image.hidden = !url;
  if (url) {
    if (image.getAttribute("src") !== url) image.src = url;
  } else image.removeAttribute("src");
}

function markPlaying() {
  const current = queue[playing]?.track;
  const status = audio.paused ? "Ⅱ" : "▶";
  for (const row of $("tracks").rows) {
    const active = current?.key === row.dataset.key;
    row.toggleAttribute("data-active", active);
    row.querySelector(".row-status")?.replaceChildren(active ? status : "");
  }
}

function displayedColumns() {
  return columnDefinitions.filter(([key]) => !state.prefs.hidden.includes(key));
}

function updateColumnWidths() {
  const columns = displayedColumns();
  const widths = columns.map(([key, , width]) => state.prefs.widths[key] ?? width);
  const table = $("track-columns").parentElement;
  table.style.minWidth = `${widths.reduce((sum, width) => sum + width, 0)}px`;
  for (const [i, column] of [...$("track-columns").children].entries()) column.style.width = `${widths[i]}px`;
}

function renderHeaders() {
  const sorts = activeSorts();
  const definitions = displayedColumns();
  $("track-columns").replaceChildren(...definitions.map(() => document.createElement("col")));
  $("track-headers").replaceChildren(...definitions.map(([key, label, defaultWidth]) => {
    const th = document.createElement("th");
    th.scope = "col";
    if (key === "selected") {
      const all = document.createElement("input");
      all.type = "checkbox";
      all.id = "check-page";
      all.setAttribute("aria-label", "勾选本页曲目");
      all.onchange = () => {
        for (const track of visible.slice(page * pageSize, (page + 1) * pageSize)) {
          if (all.checked) selection.set(track.key, track); else selection.delete(track.key);
        }
        for (const input of $("tracks").querySelectorAll("input[type=checkbox]")) input.checked = all.checked;
        updateSelection();
      };
      th.append(all);
      return th;
    }
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = label;
    button.dataset.key = key;
    const rank = sorts.findIndex((rule) => rule.key === key);
    if (rank === 0) th.setAttribute("aria-sort", sorts[0].direction === 1 ? "ascending" : "descending");
    if (rank !== -1) {
      th.dataset.sort = sorts[rank].direction === 1 ? "↑" : "↓";
      const badge = document.createElement("span");
      badge.className = "sort-order";
      badge.setAttribute("aria-hidden", "true");
      badge.textContent = ` ${th.dataset.sort}${sorts.length > 1 ? rank + 1 : ""}`;
      button.append(badge);
    }
    button.title = "点击排序，按住 Shift 添加排序列";
    button.onclick = (event) => {
      const existing = sorts.find((rule) => rule.key === key);
      const rule = { key, direction: existing ? -existing.direction : 1 };
      if (!event.shiftKey) sorts.splice(0, sorts.length, rule);
      else if (existing) Object.assign(existing, rule);
      else sorts.push(rule);
      filter();
      $("track-headers").querySelector(`button[data-key="${key}"]`)?.focus();
    };
    const handle = document.createElement("span");
    handle.className = "column-resize";
    handle.tabIndex = 0;
    handle.setAttribute("role", "separator");
    handle.setAttribute("aria-orientation", "vertical");
    handle.setAttribute("aria-label", `调整${label}列宽`);
    handle.setAttribute("aria-valuemin", "48");
    handle.setAttribute("aria-valuemax", "900");
    const width = () => state.prefs.widths[key] ?? defaultWidth;
    const resize = (value) => {
      state.prefs.widths[key] = Math.round(Math.min(900, Math.max(48, value)));
      handle.setAttribute("aria-valuenow", String(width()));
      updateColumnWidths();
    };
    handle.setAttribute("aria-valuenow", String(width()));
    handle.onpointerdown = (event) => {
      if (event.button !== 0) return;
      event.preventDefault();
      handle.setPointerCapture(event.pointerId);
      const origin = event.clientX;
      const initial = width();
      handle.onpointermove = (move) => resize(initial + move.clientX - origin);
    };
    handle.onlostpointercapture = () => { handle.onpointermove = null; persist(); };
    handle.onkeydown = (event) => {
      if (!["ArrowLeft", "ArrowRight"].includes(event.key)) return;
      event.preventDefault();
      resize(width() + (event.key === "ArrowRight" ? 12 : -12));
      persist();
    };
    th.append(button, handle);
    return th;
  }));
  updateColumnWidths();
}

function playVisible(index) {
  const track = visible[index];
  if (!track || track.unavailable) {
    $("status").textContent = "曲目暂不可用，连接曲目所在的媒体库后重试";
    return;
  }
  queue = visible.filter((item) => !item.unavailable).map((item) => ({ track: item, host: item.host }));
  const first = queue.findIndex(({ track: item }) => item.key === track.key);
  rebuildOrder(first);
  playAt(first);
}

$("download-selected").onclick = async () => {
  const files = new Map();
  for (const entry of selection.values()) {
    if (entry.unavailable) continue;
    const url = trackUrl(entry);
    const key = entry.path ? JSON.stringify([entry.device, entry.path]) : url;
    files.set(key, { url, name: entry.path?.split(/[\\/]/).pop() || entry.title || "audio" });
  }
  if (files.size > 1) $("status").textContent = "如浏览器提示，请允许下载多个文件。";
  let count = 0;
  for (const { url, name } of files.values()) {
    // Pace large selections to avoid the browser's simultaneous download limit.
    if (count && count % 8 === 0) await new Promise(resolve => setTimeout(resolve, 1000));
    downloadLink(name, url);
    count++;
  }
};

function updateSelection() {
  const entries = [...selection.values()];
  const canDownload = entries.some(track => !track.unavailable);
  $("download-selected").disabled = !canDownload;
  $("add-to-playlist").disabled = !canDownload ||
    !state.playlists.some((list) => !list.smart);
  const normal = state.playlists.find((list) => list.id === activePlaylist && !list.smart);
  $("remove-tracks").hidden = !normal;
  $("remove-tracks").disabled = !entries.length;
  const check = $("check-page");
  if (!check) return;
  const pageTracks = visible.slice(page * pageSize, (page + 1) * pageSize);
  const count = pageTracks.filter((track) => selection.has(track.key)).length;
  check.checked = !!pageTracks.length && count === pageTracks.length;
  check.indeterminate = count > 0 && !check.checked;
}

function render() {
  queueCheckpoint();
  if (renderBrowse()) return;
  page = Math.min(page, Math.max(0, Math.ceil(visible.length / pageSize) - 1));
  renderHeaders();
  const definitions = displayedColumns();
  const rows = document.createDocumentFragment();
  const start = page * pageSize;
  const pageTracks = visible.slice(start, start + pageSize);
  if (!pageTracks.some((track) => track.key === focusedKey)) focusedKey = pageTracks[0]?.key || "";
  for (const [index, track] of pageTracks.entries()) {
    const row = document.createElement("tr");
    row.dataset.id = track.id || "";
    row.dataset.key = track.key;
    row.toggleAttribute("data-unavailable", !!track.unavailable);
    row.onclick = (event) => {
      if (event.target.closest("input, select, .track-drag")) return;
      playVisible(start + index);
    };
    row.tabIndex = track.key === focusedKey ? 0 : -1;
    row.onfocus = () => {
      const previous = $("tracks").querySelector("tr[tabindex='0']");
      if (previous && previous !== row) {
        previous.tabIndex = -1;
        delete previous.dataset.focus;
      }
      focusedKey = track.key;
      row.tabIndex = 0;
      row.dataset.focus = "";
    };
    row.onkeydown = (event) => {
      if (event.target !== row) return;
      if (event.key === "Enter") {
        event.preventDefault();
        playVisible(start + index);
      }
      if (["ArrowUp", "ArrowDown"].includes(event.key)) {
        event.preventDefault();
        focusTrack(start + index + (event.key === "ArrowUp" ? -1 : 1));
      }
    };
    for (const [key] of definitions) {
      const cell = row.insertCell();
      if (key === "selected") {
        const input = document.createElement("input");
        input.type = "checkbox";
        input.checked = selection.has(track.key);
        input.setAttribute("aria-label", `勾选 ${track.title}`);
        input.onchange = () => {
          if (input.checked) selection.set(track.key, track); else selection.delete(track.key);
          updateSelection();
        };
        const status = document.createElement("span");
        status.className = "row-status";
        status.setAttribute("aria-hidden", "true");
        cell.append(input, status);
      } else if (key === "title") {
        const title = document.createElement("span");
        const original = track.title || "未命名曲目";
        translateLabel(title, original, track);
        cell.title = track.unavailable ? `${original}（媒体库不可用）` : original;
        const drag = document.createElement("span");
        drag.className = "track-drag";
        drag.textContent = "⠿";
        drag.title = "拖到歌单";
        drag.setAttribute("aria-hidden", "true");
        drag.draggable = !track.unavailable;
        drag.ondragstart = (event) => {
          dragging = selection.has(track.key) ? [...selection.values()] : [track];
          event.dataTransfer.effectAllowed = "copy";
          event.dataTransfer.setData(`application/x-${appName.toLowerCase()}-tracks`, "tracks");
        };
        drag.ondragend = clearDrag;
        cell.append(drag, title);
      } else {
        const value = trackValue(track, key);
        cell.textContent = key === "durationSec" && value ? clock(value)
          : key === "addedAt" && value ? new Date(value).toLocaleDateString()
          : key === "discNumber" ? value || "—"
          : key === "trackNumber" ? value || (selectedAlbum ? "—" : start + index + 1)
          : value ?? "—";
        if (cell.textContent === "") cell.textContent = "—";
        if (key === "artist" || key === "album") translateLabel(cell, cell.textContent);
        cell.title = cell.dataset.originalText || cell.textContent;
      }
    }
    rows.append(row);
  }
  $("tracks").replaceChildren(rows);
  markPlaying();
  updateSelection();
  $("empty").hidden = visible.length > 0;
  $("empty").textContent = libraryView === "recent" ? "当前来源没有提供添加日期" : "没有找到曲目";
  const total = visible.reduce((sum, track) => sum + (track.durationSec || 0), 0);
  const ordering = recentInferred ? (sorts.length ? " · 来源无添加日期" : " · 无日期，按入库编号") : "";
  $("summary").textContent = `${visible.length.toLocaleString()} ${view === "music" ? "首" : "章"} · ${clock(total)}${ordering}`;
  renderPages(visible.length, pageSize);
  queueTranslationRefresh();
}

function renderPages(count, size) {
  $("pages").hidden = count <= size;
  $("page-label").textContent = `${page + 1} / ${Math.max(1, Math.ceil(count / size))}`;
  $("page-back").disabled = page === 0;
  $("page-forward").disabled = (page + 1) * size >= count;
}

function focusTrack(index) {
  if (index < 0 || index >= visible.length) return;
  focusedKey = visible[index].key;
  const targetPage = Math.floor(index / pageSize);
  if (targetPage !== page) { page = targetPage; render(); }
  $("tracks").rows[index % pageSize]?.focus();
}

const browseSize = 96;
const knownHosts = new Map();
const defaultAlbumCover = "/default-cover.webp";

function albumCards(container, tracks) {
  const albums = new Map();
  for (const track of tracks) {
    const key = trackAlbum(track);
    const entry = albums.get(key);
    if (entry) {
      if (!entry.cover && track.hasArt) entry.cover = track;
    } else {
      albums.set(key, { track, cover: track.hasArt ? track : null });
    }
  }
  const ordered = [...albums].sort((a, b) => collator.compare(a[1].track.album || "", b[1].track.album || ""));
  page = Math.min(page, Math.max(0, Math.ceil(ordered.length / browseSize) - 1));
  const grid = document.createElement("div");
  grid.className = "album-grid";
  for (const [key, { track, cover }] of ordered.slice(page * browseSize, (page + 1) * browseSize)) {
    const button = document.createElement("button");
    button.className = "album-card";
    const image = document.createElement("img");
    image.className = "album-cover";
    image.alt = "";
    image.loading = "lazy";
    if (cover) {
      image.addEventListener("error", () => { image.src = defaultAlbumCover; }, { once: true });
      setCover(image, cover);
    } else {
      image.src = defaultAlbumCover;
    }
    const title = document.createElement("strong");
    translateLabel(title, track.album || "未知专辑");
    button.title = track.album || "未知专辑";
    button.append(image, title);
    button.onclick = () => {
      albumPage = page;
      albumScroll = container.scrollTop;
      selectedAlbum = key;
      albumSorts.length = 0;
      filter();
      document.querySelector(".table-view").focus();
    };
    grid.append(button);
  }
  container.append(grid);
  return ordered.length;
}

function renderBrowse() {
  const isBrowse = view === "music" && !activePlaylist && ["artists", "albums"].includes(libraryView);
  const browse = isBrowse && !selectedAlbum;
  $("browse-back").hidden = !isBrowse || !selectedAlbum;
  $("browse-collection").hidden = !browse;
  $("album-cover-size").hidden = !browse;
  $("music-collection").hidden = browse;
  $("table-actions").hidden = browse;
  $("restore-album-order").hidden = !selectedAlbum || !albumSorts.length;
  if (!browse) return false;
  const pane = $("browse-collection");
  const byArtist = libraryView === "artists";
  pane.classList.toggle("artist-browser", byArtist);
  const focusedArtist = pane.contains(document.activeElement) ? document.activeElement.dataset.artist : undefined;
  pane.replaceChildren();
  let output = pane;
  if (byArtist) {
    const split = document.createElement("div");
    split.className = "artist-columns";
    const artists = document.createElement("nav");
    artists.setAttribute("aria-label", "按艺人浏览");
    const selected = selectedArtist;
    const list = document.createElement("div");
    list.className = "artist-list";
    const find = document.createElement("input");
    find.type = "search";
    find.value = artistSearch;
    find.placeholder = "筛选艺人";
    find.setAttribute("aria-label", "筛选艺人分栏");
    const selectArtist = (value) => {
      artistScroll = list.scrollTop;
      albumScroll = 0;
      selectedArtist = value;
      filter();
    };
    const artistButton = (value, label) => {
      const button = document.createElement("button");
      button.className = "source";
      button.dataset.artist = value;
      button.title = label;
      translateLabel(button, label);
      currentItem(button, value === selected);
      button.onclick = () => selectArtist(value);
      return button;
    };
    const showArtists = () => {
      const term = artistSearch.trim().toLocaleLowerCase();
      const matched = artistChoices.filter(([, name]) =>
        name.toLocaleLowerCase().includes(term) || translatedText(name).toLocaleLowerCase().includes(term));
      list.replaceChildren(...matched.map(([id, name]) => artistButton(id, name)));
    };
    find.oninput = () => { artistSearch = find.value; showArtists(); list.scrollTop = 0; artistScroll = 0; queueTranslationRefresh(); };
    list.onscroll = () => { if (list.isConnected) artistScroll = list.scrollTop; };
    showArtists();
    artists.append(artistButton("", "所有艺人"), find, list);
    output = document.createElement("section");
    output.className = "artist-albums";
    output.tabIndex = 0;
    output.setAttribute("aria-label", "艺人专辑");
    split.append(artists, output);
    pane.append(split);
    list.scrollTop = artistScroll;
    if (focusedArtist !== undefined) {
      [...artists.querySelectorAll("button")].find((button) => button.dataset.artist === focusedArtist)
        ?.focus({ preventScroll: true });
    }
  }
  const count = albumCards(output, visible);
  if (!count) output.append("没有找到专辑");
  if (byArtist) {
    output.scrollTop = albumScroll;
    output.onscroll = () => { if (output.isConnected) albumScroll = output.scrollTop; };
  }
  queueTranslationRefresh();
  $("summary").textContent = `${count.toLocaleString()} 张专辑`;
  renderPages(count, browseSize);
  return true;
}

function renderPlaylists() {
  const container = $("playlists");
  const fragment = document.createDocumentFragment();
  for (const [index, list] of state.playlists.entries()) {
    const row = document.createElement("div");
    row.className = "playlist-row";
    const open = document.createElement("button");
    open.className = "source";
    open.textContent = list.name;
    open.title = list.smart ? `智能歌单 · ${list.name}` : list.name;
    currentItem(open, list.id === activePlaylist);
    open.onclick = () => selectView("playlist", list.id);
    const more = document.createElement("button");
    more.type = "button";
    more.className = "playlist-more";
    more.textContent = "⋯";
    more.setAttribute("aria-label", `${list.name}的操作`);
    const menu = document.createElement("div");
    menu.id = `playlist-menu-${index}`;
    menu.className = "playlist-menu";
    menu.setAttribute("popover", "auto");
    menu.setAttribute("aria-label", more.getAttribute("aria-label"));
    more.setAttribute("popovertarget", menu.id);
    more.onclick = () => positionMenu(menu, more.getBoundingClientRect().left, more.getBoundingClientRect().bottom);
    row.oncontextmenu = (event) => {
      event.preventDefault();
      positionMenu(menu, event.clientX, event.clientY);
      menu.showPopover();
    };
    const actions = [
      [list.smart ? "重命名 / 编辑规则" : "重命名", () => editPlaylist(list.smart, list)],
      ["导出 M3U8", async () => {
        if (!list.smart) await connectPlaylistSources(list);
        exportPlaylist(list);
      }],
      ["删除", () => {
        if (!window.confirm(`删除歌单「${list.name}」？`)) return;
        state.playlists = state.playlists.filter((candidate) => candidate.id !== list.id);
        persist();
        if (activePlaylist === list.id) selectView("songs");
        else renderPlaylists();
      }],
    ];
    for (const [label, action] of actions) {
      const button = document.createElement("button");
      button.type = "button";
      button.textContent = label;
      button.onclick = () => { menu.hidePopover(); action(); };
      menu.append(button);
    }
    menu.addEventListener("toggle", (event) => {
      more.setAttribute("aria-expanded", String(event.newState === "open"));
      if (event.newState === "open") menu.firstElementChild?.focus();
      else if (menu.contains(document.activeElement)) more.focus();
    });
    menu.onkeydown = (event) => {
      if (!["ArrowUp", "ArrowDown"].includes(event.key)) return;
      event.preventDefault();
      const buttons = [...menu.querySelectorAll("button")];
      const current = buttons.indexOf(document.activeElement);
      const step = event.key === "ArrowDown" ? 1 : -1;
      buttons[(current + step + buttons.length) % buttons.length]?.focus();
    };
    if (!list.smart) {
      row.ondragover = (event) => {
        if (!dragging.length) return;
        event.preventDefault();
        event.dataTransfer.dropEffect = "copy";
        row.dataset.drop = "";
      };
      row.ondragleave = (event) => {
        if (!row.contains(event.relatedTarget)) row.removeAttribute("data-drop");
      };
      row.ondrop = (event) => {
        if (!dragging.length) return;
        event.preventDefault();
        addTracks(list, dragging);
        clearDrag();
      };
    }
    row.append(open, more, menu);
    fragment.append(row);
  }
  container.replaceChildren(fragment);
  $("add-to-playlist").replaceChildren(new Option("加入歌单…", ""), ...state.playlists
    .filter((list) => !list.smart)
    .map((list) => new Option(list.name, list.id)));
  updateSelection();
}

function positionMenu(menu, left, top) {
  menu.style.left = `${Math.max(4, Math.min(left, innerWidth - 186))}px`;
  menu.style.top = `${Math.max(4, Math.min(top, innerHeight - 128))}px`;
}

function clearDrag() {
  dragging = [];
  for (const row of $("playlists").querySelectorAll("[data-drop]")) row.removeAttribute("data-drop");
}

function editPlaylist(smart, list) {
  playlistDraft = { smart, list };
  $("playlist-editor-title").textContent = list ? "编辑歌单" : smart ? "新建智能歌单" : "新建歌单";
  $("playlist-name").value = list?.name || "";
  $("playlist-rules").hidden = !smart;
  $("rule-plays").value = list?.rules?.plays ?? "";
  $("rule-year").value = list?.rules?.year ?? "";
  $("rule-genre").value = list?.rules?.genre ?? "";
  $("playlist-editor").showModal();
  $("playlist-name").focus();
}

function addTracks(list, tracks) {
  const keys = new Set(list.tracks.map((track) => track.key));
  const fresh = [];
  for (const track of tracks) {
    if (!track.unavailable && !keys.has(track.key)) {
      fresh.push(trackReference(track));
      keys.add(track.key);
    }
  }
  list.tracks.push(...fresh);
  const saved = !fresh.length || persist();
  if (saved) $("status").textContent = fresh.length ? `已加入 ${fresh.length} 首 · ${list.name}` : "歌单已包含所选曲目";
  if (activePlaylist === list.id) filter();
}

async function connectPlaylistSources(list) {
  const devices = new Map(list.tracks.filter((ref) => !deviceLibraries.has(ref.device)).map((ref) => [ref.device, ref.host]));
  await Promise.allSettled([...devices].map(async ([device, oldHost]) => {
    const host = discoveredPeers.find((entry) => entry.id === device)?.address ?? knownHosts.get(device) ?? oldHost;
    const response = await fetchOk(resourceUrl("library", host, host ? { device } : {}), { signal: AbortSignal.timeout(8000) });
    const snapshot = await response.json();
    if (Array.isArray(snapshot.music) && sourceId(snapshot, host) === device) cacheLibrary(snapshot, host);
  }));
}

async function resolvePlaylist() {
  const list = state.playlists.find((item) => item.id === activePlaylist);
  if (!list || list.smart) return;
  await connectPlaylistSources(list);
  if (list.id === activePlaylist && view === "music") {
    const current = viewCheckpoint();
    restoreTracks(current);
  }
}

function download(name, content, type) {
  const url = URL.createObjectURL(new Blob([content], { type }));
  downloadLink(name, url);
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function downloadLink(name, url) {
  const link = document.createElement("a");
  link.download = name.replace(/[\\/:*?"<>|]/g, "_");
  link.href = url;
  link.click();
}

function exportPlaylist(list) {
  const tracks = refsForPlaylist(list);
  const lines = ["#EXTM3U"];
  for (const track of tracks) {
    if (track.unavailable) continue;
    const name = [track.artist, track.title].filter(Boolean).join(" - ").replace(/[\r\n]/g, " ");
    lines.push(`#EXTINF:${track.durationSec || 0},${name}`, new URL(trackUrl(track), location.href).href);
  }
  download(`${list.name}.m3u8`, lines.join("\n") + "\n", "application/vnd.apple.mpegurl");
  const unavailable = tracks.filter((track) => track.unavailable).length;
  if (unavailable) $("status").textContent = `${unavailable} 首暂不可用，曲目引用保留在歌单中`;
}

function renderColumnMenu() {
  $("column-menu").replaceChildren(...columnDefinitions.map(([key, name]) => {
    const label = document.createElement("label");
    const input = document.createElement("input");
    input.type = "checkbox";
    input.checked = !state.prefs.hidden.includes(key);
    input.disabled = key === "title";
    input.onchange = () => {
      if (input.checked) state.prefs.hidden = state.prefs.hidden.filter((column) => column !== key);
      else {
        state.prefs.hidden.push(key);
        pruneSorts();
      }
      persist();
      filter();
    };
    label.append(input, name);
    return label;
  }));
  const reset = document.createElement("button");
  reset.textContent = "恢复默认列";
  reset.onclick = () => {
    const defaults = defaultPreferences();
    Object.assign(state.prefs, { hidden: defaults.hidden, widths: defaults.widths });
    pruneSorts();
    persist();
    renderColumnMenu();
    filter();
  };
  $("column-menu").append(reset);
}

function applyAlbumCoverSize() {
  const size = $("album-cover-size");
  size.value = String(state.prefs.albumCoverSize);
  $("browse-collection").style.setProperty("--album-cover-size", `${size.value}px`);
}

function setupCollections() {
  const coverSize = $("album-cover-size");
  coverSize.min = String(albumCoverSize.min);
  coverSize.max = String(albumCoverSize.max);
  coverSize.oninput = () => {
    state.prefs.albumCoverSize = coverSize.valueAsNumber;
    applyAlbumCoverSize();
  };
  coverSize.onchange = persist;
  applyAlbumCoverSize();
  $("new-playlist").onclick = () => editPlaylist(false);
  $("new-smart").onclick = () => editPlaylist(true);
  $("dismiss-playlist").onclick = () => $("playlist-editor").close();
  $("playlist-form").onsubmit = (event) => {
    event.preventDefault();
    const name = $("playlist-name").value.trim();
    if (!name) { $("playlist-name").focus(); return; }
    const { smart, list } = playlistDraft;
    const entry = list || { id: Array.from(crypto.getRandomValues(new Uint32Array(4)), (value) => value.toString(16)).join("-"), smart, tracks: [] };
    entry.name = name;
    if (smart) entry.rules = {
      plays: $("rule-plays").value === "" ? null : Number($("rule-plays").value),
      year: $("rule-year").value === "" ? null : Number($("rule-year").value),
      genre: $("rule-genre").value.trim(),
    };
    if (!list) state.playlists.push(entry);
    persist();
    $("playlist-editor").close();
    if (!list || activePlaylist === entry.id) selectView("playlist", entry.id);
    else renderPlaylists();
  };
  $("add-to-playlist").onchange = () => {
    const list = state.playlists.find((entry) => entry.id === $("add-to-playlist").value);
    if (list) addTracks(list, [...selection.values()]);
    $("add-to-playlist").value = "";
  };
  $("remove-tracks").onclick = () => {
    const list = state.playlists.find((entry) => entry.id === activePlaylist && !entry.smart);
    if (!list) return;
    list.tracks = list.tracks.filter((track) => !selection.has(track.key));
    selection.clear();
    persist();
    filter();
  };
  $("browse-back").onclick = () => {
    selectedAlbum = "";
    albumSorts.length = 0;
    filter({ page: albumPage });
    currentPane().scrollTop = albumScroll;
  };
  $("restore-album-order").onclick = () => {
    albumSorts.length = 0;
    filter();
  };
  renderColumnMenu();
  renderPlaylists();
}

function currentItem(element, current) {
  if (current) element.setAttribute("aria-current", "true");
  else element.removeAttribute("aria-current");
}

function markSource() {
  currentItem($("local"), !peer);
  for (const node of $("peers").children) {
    currentItem(node, node.dataset.address === peer);
  }
}

async function loadLibrary(host = "", { device: expected, restoring = false, refresh = false } = {}) {
  request?.abort();
  const controller = new AbortController();
  request = controller;
  $("status").textContent = "正在读取音乐库…";
  const discovered = discoveredPeers.find((entry) => entry.address === host)?.id;
  const query = {};
  if (expected || discovered) query.device = expected || discovered;
  if (restoring) query.cached = "1";
  if (refresh) query.refresh = "1";
  const url = resourceUrl("library", host, query);
  try {
    const response = await fetchOk(url, { signal: controller.signal });
    const snapshot = await response.json();
    if (!Array.isArray(snapshot.music)) throw new Error("对方未返回兼容的音乐库");
    if (controller.signal.aborted) return;
    if (viewingDevice && !restoring) rememberTab(viewCheckpoint());
    const device = cacheLibrary(snapshot, host);
    if (host) knownHosts.set(device, host);
    peer = host;
    viewingDevice = device;
    library = snapshot;
    const source = snapshot.deviceName || host;
    const usedCache = response.headers.get("X-Pod-Catalog");
    $("status").textContent = !host ? "本机媒体" : usedCache === "offline" ? `${source} · 离线目录`
      : usedCache === "cached" ? `${source} · 缓存目录` : source;
    markSource();
    if (!restoring) {
      const last = [...tabs.values()].reverse().find(tab => tab.device === device);
      const target = last || decodeView({ view, libraryView, playlist: activePlaylist });
      restoreView(refresh ? { ...target, bookItems: null } : target);
    }
    queueCheckpoint();
    return true;
  } catch (err) {
    if (!controller.signal.aborted) $("status").textContent = err.message;
    return false;
  }
}

async function refreshPeers() {
  try {
    const [peers, relay] = await Promise.all([
      fetchOk("/player/peers", { signal: AbortSignal.timeout(5000) }).then(r => r.json()).catch(() => []),
      location.hostname === "127.0.0.1"
        ? fetchOk("/player/receiver/source", { cache: "no-store", signal: AbortSignal.timeout(3000) }).then(r => r.json()).catch(() => undefined)
        : null,
    ]);
    // A failed poll says nothing about pairing. Only clear a library when
    // the receiver explicitly reports a removed or replaced pairing.
    if (relay !== undefined) {
      for (const device of deviceLibraries.keys()) {
        if (device.startsWith("relay:") && device !== relay?.address) {
          deviceLibraries.delete(device);
          knownHosts.delete(device);
        }
      }
      if (peer.startsWith("relay:") && peer !== relay?.address) loadLibrary();
    }
    if (relay) peers.unshift({ ...relay, id: relay.address });
    discoveredPeers = peers;
    const focused = document.activeElement?.dataset.address;
    if (focused && peers.length === $("peers").children.length &&
        peers.every((entry, i) => entry.address === $("peers").children[i].dataset.address)) return;
    $("peers").replaceChildren(...peers.map(({ name, address }) => {
      const button = document.createElement("button");
      button.className = "source";
      button.textContent = name;
      button.title = address;
      button.dataset.address = address;
      button.addEventListener("click", () => loadLibrary(address));
      return button;
    }));
    markSource();
  } catch { /* Manual connection remains available. */ }
}

function bounds() {
  const track = queue[playing]?.track;
  const start = (track?.startMs || 0) / 1000;
  const end = track?.endMs ? track.endMs / 1000 : audio.duration;
  return { start, length: Number.isFinite(end) ? Math.max(0, end - start) : 0 };
}

function progress() {
  const { start, length } = bounds();
  const elapsed = Math.max(0, audio.currentTime - start);
  $("seek").disabled = !length;
  $("seek").max = String(length || 1);
  $("seek").value = String(Math.min(elapsed, length));
  paintProgress(elapsed, length);
  const track = queue[playing]?.track;
  $("elapsed").disabled = !track;
  const remaining = state.prefs.remaining;
  const time = remaining ? `−${clock(length - elapsed)}` : clock(elapsed);
  $("elapsed").textContent = track ? time : "";
  $("elapsed").setAttribute("aria-label", track
    ? (remaining ? `剩余时间 ${time}，切换已播时间` : `已播时间 ${time}，切换剩余时间`)
    : "切换已播与剩余时间");
  $("duration").textContent = track ? clock(length) : "";
  if (!audio.paused && track?.endMs && audio.currentTime * 1000 >= track.endMs) {
    finishTrack();
    return;
  }
  if ("mediaSession" in navigator && length) {
    navigator.mediaSession.setPositionState({
      duration: length, position: Math.min(elapsed, length), playbackRate: audio.playbackRate,
    });
  }
}

function rebuildOrder(first = playing) {
  const order = queue.map((_, index) => index);
  if (!state.prefs.shuffle || first < 0) { playOrder = order; return; }
  const others = order.filter((index) => index !== first);
  for (let i = others.length - 1; i > 0; i--) {
    const other = Math.floor(Math.random() * (i + 1));
    [others[i], others[other]] = [others[other], others[i]];
  }
  playOrder = [first, ...others];
}

function renderRepeat() {
  const { repeat } = state.prefs;
  const button = $("repeat");
  const label = { off: "循环播放：关闭", all: "循环播放：列表循环", one: "循环播放：单曲循环" }[repeat];
  button.title = label;
  button.setAttribute("aria-label", label);
  button.setAttribute("aria-pressed", String(repeat !== "off"));
  button.dataset.mode = repeat;
}

function applyPlaybackPreferences() {
  const { volume, shuffle } = state.prefs;
  audio.volume = volume;
  $("volume").value = String(volume);
  $("shuffle").setAttribute("aria-pressed", String(shuffle));
  renderRepeat();
  rebuildOrder();
  progress();
}

function playAudio() {
  if (!queue[playing]) return;
  if (autoSpeechUrl) finishAutomaticIntro(false);
  audio.play().catch((err) => {
    if (err.name !== "AbortError") $("status").textContent = "无法播放此曲目。请检查连接或音频格式。";
  });
}

function trackUrl(track) {
  return track.audiobook ? resourceUrl("audiobook", track.host, { path: track.path })
    : mediaUrl("music", track.host, track.mediaId || track.id);
}

function albumArtwork(track) {
  const albumCover = !track.audiobook && (track.albumId || track.album)
    ? deviceLibraries.get(track.device)?.albumCovers.get(trackAlbum(track))
    : null;
  return [...new Set([coverUrl(track), coverUrl(albumCover)].filter(Boolean))];
}

function setAlbumCover(image, track, artwork = track ? albumArtwork(track) : []) {
  const [first, alternate] = artwork;
  const sources = [first, alternate, defaultAlbumCover].filter(Boolean);
  image.onerror = () => {
    sources.shift();
    if (sources.length) image.src = sources[0];
    else image.hidden = true;
  };
  image.hidden = false;
  if (image.getAttribute("src") !== sources[0]) image.src = sources[0];
}

function renderDetails() {
  const track = queue[playing]?.track;
  if (!track) return;
  translateLabel($("details-title"), track.title || "未命名曲目", track);
  trackByline($("details-artist"), track);
  queueTranslationRefresh();
  setAlbumCover($("details-art"), track);
  const pairs = [["流派", track.genre], ["年份", track.year], ["时长", track.durationSec ? clock(track.durationSec) : ""],
    ["播放次数", trackValue(track, "playCount")], ["来源", track.host || "本机媒体库"]];
  const details = [];
  for (const [key, value] of pairs) {
    if (value === undefined || value === "") continue;
    const label = document.createElement("dt");
    const data = document.createElement("dd");
    label.textContent = key;
    data.textContent = value || (key === "播放次数" ? "0" : "—");
    details.push(label, data);
  }
  $("details-meta").replaceChildren(...details);
}

function playAt(index, restored) {
  const entry = queue[index];
  if (!entry) return;
  const queuedIntro = introOnce && !introJob;
  finishAutomaticIntro(false);
  introOnce = queuedIntro;
  playing = index;
  $("details-intro").textContent = "";
  completed = restored?.completed ?? false;
  pendingMediaResume = restored;
  if (!restored) unresolvedPlayback = null;
  const { track, host } = entry;
  audio.src = trackUrl(track);
  translateLabel($("playing-title"), track.title || "未命名曲目", track);
  trackByline($("playing-artist"), track);
  renderResourceControls();
  queueTranslationRefresh();
  $("now-info").disabled = false;
  $("now-cover").disabled = false;
  const artwork = albumArtwork(track);
  setAlbumCover($("now-art"), track, artwork);
  if ($("now-details").open) renderDetails();
  $("status").textContent = host || "本机媒体";
  if ("mediaSession" in navigator && typeof MediaMetadata !== "undefined") {
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title || "未命名曲目", artist: track.artist || "", album: track.album || "",
      artwork: artwork.map((src) => ({ src })),
    });
  }
  markPlaying();
  progress();
  if (!restored) {
    playAudio();
    if (introOnce || state.prefs.introAlways) introduceTrack();
    queueCheckpoint();
  }
}

function next() {
  const position = playOrder.indexOf(playing);
  const following = playOrder[position + 1];
  if (following !== undefined) playAt(following);
  else if (state.prefs.repeat === "all" && playOrder.length) {
    if (state.prefs.shuffle && playOrder.length > 1) {
      const last = playing;
      rebuildOrder(last);
      playOrder.push(playOrder.shift());
    }
    playAt(playOrder[0]);
  } else audio.pause();
}

function previous() {
  const { start } = bounds();
  const position = playOrder.indexOf(playing);
  if (audio.currentTime - start > 3) {
    audio.currentTime = start;
  } else if (position > 0) {
    playAt(playOrder[position - 1]);
  } else if (position === 0 && state.prefs.repeat === "all") {
    playAt(playOrder.at(-1));
  } else if (audio.readyState) {
    audio.currentTime = start;
  }
}

function finishTrack() {
  const track = queue[playing]?.track;
  if (!track || completed) return;
  completed = true;
  const stats = state.stats[track.key] ||= { plays: 0 };
  stats.plays++;
  persist();
  const row = [...$("tracks").rows].find((entry) => entry.dataset.key === track.key);
  const column = displayedColumns().findIndex(([key]) => key === "playCount");
  if (row && column >= 0) row.cells[column].textContent = trackValue(track, "playCount");
  if ($("now-details").open) renderDetails();
  const smartList = state.playlists.some((item) => item.id === activePlaylist && item.smart);
  if (!isBookView() && (smartList || activeSorts().some(({ key }) => key === "playCount"))) filter();
  if (state.prefs.repeat === "one") {
    audio.currentTime = bounds().start;
    completed = false;
    playAudio();
  } else next();
}

function togglePlayback() {
  if (autoSpeechUrl) {
    finishAutomaticIntro(true);
    return;
  }
  if (playing < 0 && visible.length && !isBookView()) {
    const index = visible.findIndex((track, position) => position >= page * pageSize && !track.unavailable);
    if (index >= 0) playVisible(index);
  } else if (playing >= 0) {
    if (audio.paused) {
      const { start, length } = bounds();
      if (completed || audio.ended || (length && audio.currentTime >= start + length)) {
        completed = false;
        audio.currentTime = start;
      }
      playAudio();
    } else audio.pause();
  }
}

audio.addEventListener("loadedmetadata", () => {
  const { start, length } = bounds();
  const restored = pendingMediaResume;
  pendingMediaResume = undefined;
  audio.currentTime = start + (restored ? Math.min(restored.offset, length || restored.offset) : 0);
  progress();
  if (restored && !restored.paused && !restored.completed) {
    audio.play().catch((error) => {
      if (error.name === "NotAllowedError") $("status").textContent = "已恢复播放位置，点击播放继续";
    });
  }
});
for (const event of ["timeupdate", "durationchange"]) audio.addEventListener(event, progress);
for (const event of ["play", "pause", "ended"]) {
  audio.addEventListener(event, () => {
    $("play").textContent = audio.paused ? "▶" : "⏸";
    $("play").setAttribute("aria-label", audio.paused ? "播放" : "暂停");
    $("play").title = $("play").getAttribute("aria-label");
    markPlaying();
  });
}
audio.addEventListener("ended", finishTrack);
audio.addEventListener("error", () => {
  $("status").textContent = "无法读取音频。请检查服务器和浏览器支持的格式。";
});
function paintProgress(elapsed, length) {
  $("seek-fill").style.width = `${length ? Math.min(100, elapsed / length * 100) : 0}%`;
}

const seek = $("seek");

function seekTo(elapsed) {
  const { start, length } = bounds();
  if (!length) return;
  audio.currentTime = start + elapsed;
  paintProgress(elapsed, length);
}

seek.oninput = () => seekTo(Number(seek.value));

function seekWithPointer(event) {
  const { left, width } = seek.getBoundingClientRect();
  const fraction = Math.min(1, Math.max(0, (event.clientX - left) / width));
  seek.value = String(fraction * Number(seek.max));
  seekTo(Number(seek.value));
}

seek.onpointerdown = (event) => {
  if (seek.disabled || !event.isPrimary || event.button !== 0) return;
  event.preventDefault();
  seek.focus();
  seek.setPointerCapture(event.pointerId);
  seekWithPointer(event);
};
seek.onpointermove = seek.onpointerup = (event) => {
  if (!seek.disabled && seek.hasPointerCapture(event.pointerId)) seekWithPointer(event);
};
$("volume").oninput = () => {
  state.prefs.volume = Number($("volume").value);
  audio.volume = state.prefs.volume;
  persist();
};
$("shuffle").onclick = () => {
  state.prefs.shuffle = !state.prefs.shuffle;
  applyPlaybackPreferences();
  persist();
};
$("repeat").onclick = () => {
  state.prefs.repeat = { off: "all", all: "one", one: "off" }[state.prefs.repeat];
  renderRepeat();
  persist();
};
$("elapsed").onclick = () => {
  state.prefs.remaining = !state.prefs.remaining;
  persist();
  progress();
};
$("now-cover").onclick = $("now-info").onclick = () => {
  renderDetails();
  $("now-details").showModal();
};
$("play").onclick = togglePlayback;
$("previous").onclick = previous;
$("next").onclick = next;
if ("mediaSession" in navigator) {
  for (const [action, run] of Object.entries({ play: playAudio, pause: () => audio.pause(), previoustrack: previous, nexttrack: next })) {
    try { navigator.mediaSession.setActionHandler(action, run); } catch { /* Platform-specific media keys. */ }
  }
}

function renderView(saved) {
  queueCheckpoint();
  const books = isBookView();
  for (const button of $("library-views").querySelectorAll("button")) {
    currentItem(button, button.dataset.libraryView === (view === "music" ? libraryView : view));
  }
  $("genre-label").hidden = libraryView !== "genres" || view !== "music";
  renderPlaylists();
  $("audiobook-filter").hidden = view !== "audiobooks";
  if (books) {
    $("browse-collection").hidden = true;
    $("album-cover-size").hidden = true;
    $("browse-back").hidden = true;
    $("table-actions").hidden = true;
  }
  $("music-collection").hidden = books;
  $("book-filters").hidden = view !== "books";
  $("recent-reading").hidden = view !== "shelf";
  $("book-collection").hidden = !books;
  $("search").placeholder = books ? "搜索书名或作者" : "搜索曲名、艺人或专辑";
  $("search").setAttribute("aria-label", books ? "搜索图书" : "搜索音乐与有声书");
  if (!books) return restoreTracks(saved);
  $("pages").hidden = true;
  if (view === "books") {
    options($("book-root"), new Map((library.ebookRoots || []).map((root) => [
      root.key, `${root.displayName}（${root.bookCount.toLocaleString()}）`,
    ])), "选择书库", saved.bookRoot);
    if (!$("book-root").value && $("book-root").options.length > 1) $("book-root").selectedIndex = 1;
    $("random-books").disabled = !$("book-root").value;
  }
  if (view === "shelf") displayShelf();
  else if (saved.bookItems && (saved.bookRoot === $("book-root").value || !library.ebookRoots?.length)) {
    displayBooks(saved.bookItems);
  } else return loadBooks(false, saved.top);
  $("book-collection").scrollTop = saved.top;
  if (saved.reading) readBook(saved.reading);
}

function bookKey(book) { return JSON.stringify([book.device, book.path]); }

function bookHost(book) {
  if (book.device === viewingDevice) return peer;
  return discoveredPeers.find(entry => entry.id === book.device)?.address ?? knownHosts.get(book.device) ?? book.host;
}

function displayShelf() {
  const term = $("search").value.trim().toLocaleLowerCase();
  const matches = [...recentBooks.values()].reverse().filter(book =>
    `${book.title} ${book.author}`.toLocaleLowerCase().includes(term));
  displayBooks(matches);
}

function readBook(book) {
  const pane = $("book-collection");
  bookScroll = pane.scrollTop;
  const key = bookKey(book);
  const host = bookHost(book);
  reading = { ...book, host };
  const entry = { ...reading };
  const shelf = view === "shelf";
  let opened = false;
  openReader(book.title, book.path, resourceUrl("ebook", host, { path: book.path }), {
    back: shelf ? "书架" : "书库",
    point: recentBooks.get(key)?.point,
    onProgress(point) {
      if (!opened) {
        recentBooks.delete(key);
        recentBooks.set(key, entry);
        opened = true;
      }
      entry.point = point;
      queueCheckpoint();
    },
    onClose() {
      reading = null;
      if (shelf && opened && view === "shelf") displayShelf();
      pane.scrollTop = bookScroll;
      queueCheckpoint();
    },
  });
}

// Fill the visible area even when a search only returns a single book.
const shelfLayout = new ResizeObserver(([entry]) => {
  const bays = entry.target.querySelector(".shelf-bays");
  const pitch = parseFloat(getComputedStyle(entry.target).getPropertyValue("--pitch"));
  const count = Math.ceil(entry.contentRect.height / pitch);
  while (bays.childElementCount > count) bays.lastElementChild.remove();
  while (bays.childElementCount < count) {
    const bay = document.createElement("div");
    bay.className = "shelf-bay";
    const back = document.createElement("div");
    back.className = "back";
    bay.append(back);
    bays.append(bay);
  }
});

function displayBooks(books) {
  bookItems = view === "books" ? books.map(({ path, title, author, hasCover }) => ({ path, title, author, hasCover })) : null;
  queueCheckpoint();
  const pane = $("book-collection");
  const list = document.createElement("ul");
  for (const book of books) {
    const row = document.createElement("li");
    const binding = document.createElement("button");
    const title = book.title || book.path.split(/[\\/]/).at(-1);
    const source = view === "shelf" ? book : { ...book, device: viewingDevice, host: peer };
    const location = view === "shelf" ? (source.host ? discoveredPeers.find(item => item.id === source.device)?.name || source.host : "本机") : "";
    binding.title = [title, book.author, location].filter(Boolean).join(" · ");
    binding.setAttribute("aria-label", binding.title);
    const label = document.createElement("strong");
    label.textContent = title;
    const author = document.createElement("small");
    author.textContent = book.author || "";
    binding.append(label, author);
    let hash = 0;
    for (const char of title) hash = (hash * 31 + char.codePointAt(0)) >>> 0;
    binding.dataset.binding = hash % 6;
    if (book.hasCover || /\.(epub|mobi|azw3?)$/i.test(book.path)) {
      const cover = new Image();
      cover.alt = "";
      cover.loading = "lazy";
      cover.onload = () => binding.classList.add("illustrated");
      cover.onerror = () => cover.remove();
      cover.src = resourceUrl("book-cover", bookHost(source), { path: book.path });
      binding.append(cover);
    }
    binding.onclick = () => readBook({ title, path: book.path, author: book.author, hasCover: book.hasCover,
      device: source.device, host: source.host });
    row.append(binding);
    list.append(row);
  }
  const empty = document.createElement("p");
  empty.textContent = "没有找到图书";
  if (view === "shelf" && !recentBooks.size) empty.textContent = "从书库打开一本书，最近阅读的图书会出现在这里";
  if (view === "books" && !library.ebookRoots?.length) empty.textContent = "请先在设置中添加图书文件夹";
  const cabinet = document.createElement("div");
  cabinet.className = "cabinet";
  const bays = document.createElement("div");
  bays.className = "shelf-bays";
  bays.setAttribute("aria-hidden", "true");
  cabinet.append(bays, books.length ? list : empty);
  shelfLayout.disconnect();
  pane.replaceChildren(cabinet);
  shelfLayout.observe(cabinet);
  $("summary").textContent = `${books.length} 本`;
}

async function loadBooks(random = false, top = 0) {
  clearTimeout(bookTimer);
  closeReader();
  $("book-collection").scrollTop = top;
  bookRequest?.abort();
  const controller = new AbortController();
  bookRequest = controller;
  const rootKey = $("book-root").value;
  const root = library.ebookRoots?.find((entry) => entry.key === rootKey);
  const query = $("search").value.trim();
  const pane = $("book-collection");
  $("pages").hidden = true;
  $("random-books").disabled = !root;
  if (!root) { displayBooks([]); return; }
  let books = (library.ebooks || []).filter((book) => book.rootKey === rootKey);
  if (!root.fastScan) {
    if (random) {
      const pool = books.slice();
      books = [];
      while (pool.length && books.length < 20) books.push(...pool.splice(Math.floor(Math.random() * pool.length), 1));
    } else {
      const term = query.toLocaleLowerCase();
      books = books.filter((book) => `${book.title} ${book.author}`.toLocaleLowerCase().includes(term));
    }
    displayBooks(books.slice(0, 300));
    pane.scrollTop = top;
    return;
  }
  bookItems = null;
  pane.textContent = "正在读取书库…";
  const sample = random || !query;
  try {
    const url = resourceUrl(sample ? "book-random" : "book-search", peer,
      sample ? { rootKey, count: "20" } : { rootKey, q: query, limit: "100" });
    const response = await fetchOk(url, { signal: controller.signal });
    const result = await response.json();
    if (!controller.signal.aborted) {
      displayBooks(result.books || []);
      pane.scrollTop = top;
    }
  } catch (err) {
    if (!controller.signal.aborted) pane.textContent = err.message;
  }
}

for (const button of $("library-views").querySelectorAll("button")) {
  button.onclick = () => selectView(button.dataset.libraryView);
}
$("book-root").onchange = () => loadBooks();
$("random-books").onclick = () => { $("search").value = ""; loadBooks(true); };
$("search").oninput = () => {
  clearTimeout(bookTimer);
  if (!isBookView()) { filter(); return; }
  closeReader();
  if (view === "shelf") { displayShelf(); return; }
  bookItems = null;
  bookRequest?.abort();
  bookTimer = setTimeout(() => { if (view === "books") loadBooks(); }, 250);
};
$("clear-search").onclick = () => {
  const search = $("search");
  search.value = "";
  search.dispatchEvent(new Event("input", { bubbles: true }));
  search.focus();
};
$("audiobook-filter").onchange = () => filter();
$("genre").onchange = () => filter();
for (const [id, offset] of [["page-back", -1], ["page-forward", 1]]) {
  $(id).onclick = () => {
    page += offset;
    albumScroll = 0;
    const pane = $("browse-collection").hidden ? document.querySelector(".table-view") : $("browse-collection");
    pane.scrollTop = 0;
    render();
  };
}
$("local").onclick = () => loadLibrary();
$("refresh").onclick = () => { loadLibrary(peer, { refresh: true }); refreshPeers(); };
document.addEventListener("keydown", (event) => {
  if (event.defaultPrevented || document.querySelector("dialog[open], [popover]:popover-open") || event.altKey ||
      event.ctrlKey || event.metaKey || event.target.closest("input, select, textarea, [contenteditable]")) return;
  const target = event.target;
  if (event.code === "Space" && !event.repeat &&
      !target.closest("button, summary, a")) {
    event.preventDefault();
    togglePlayback();
  }
  if (target.matches(".table-view") && ["ArrowDown", "ArrowUp"].includes(event.key)) {
    event.preventDefault();
    focusTrack(page * pageSize + (event.key === "ArrowUp" ? Math.min(pageSize, visible.length - page * pageSize) - 1 : 0));
  }
});

function trackByline(node, track) {
  const elements = [track.artist, track.album].filter(Boolean).map((value) => {
    const span = document.createElement("span");
    translateLabel(span, value);
    return span;
  });
  node.replaceChildren(...elements.flatMap((span, index) => index ? [" · ", span] : [span]));
}

const autoNarration = $("auto-narration");
const translatedCache = new Map();
const attemptedTranslations = new Set();
let translationRefresh;
let cacheRevision;
let lastSpokenWork;
let introOnce = false;
let introJob;
let autoSpeechUrl;
let resumeAfterIntro = false;
let introMissRevision;
let revisionRequest = false;

function translatedText(text) {
  return state.prefs.translation ? translatedCache.get(text.trim()) || text : text;
}

const labelParts = new WeakMap();

function translateLabel(element, text, track) {
  element.dataset.originalText = text;
  labelParts.set(element, track?.title ? titleParts(track) : [text]);
  updateLabel(element);
}

function updateLabel(element) {
  const parts = labelParts.get(element);
  const original = element.dataset.originalText;
  const full = translatedCache.get(original.trim());
  element.textContent = state.prefs.translation && !full && parts?.every(part => translatedCache.get(part.trim()))
    ? parts.map(translatedText).join(" ") : translatedText(original);
}

function updateTranslatedLabels() {
  document.querySelectorAll("[data-original-text]").forEach(updateLabel);
}

function clearTranslationCache() {
  translatedCache.clear();
  attemptedTranslations.clear();
}

function queueTranslationRefresh() {
  if (!state.prefs.translation) return;
  clearTimeout(translationRefresh);
  translationRefresh = setTimeout(refreshTranslationLabels, 70);
}

async function refreshTranslationLabels() {
  if (!state.prefs.translation) return;
  const lang = state.prefs.translationLanguage;
  const labels = [...document.querySelectorAll("[data-original-text]")];
  const composed = labels.flatMap(element => {
    const parts = labelParts.get(element);
    return parts?.length === 2 ? [[element.dataset.originalText, ...parts]] : [];
  });
  const texts = [...new Set(labels.flatMap(element => [element.dataset.originalText, ...(labelParts.get(element) || [])])
    .map(text => text.trim())
    .filter((text) => text && !translatedCache.has(text)))].slice(0, 1024);
  const current = queue[playing]?.track;
  const sources = current && !current.audiobook ? [...titleParts(current), current.artist, current.album] : [];
  if (!texts.length && !sources.some(s => s && !translatedCache.get(s.trim()) && !attemptedTranslations.has(s.trim()))) return;
  try {
    const response = await post("/player/resource-lookup", { lang, texts, composed });
    const data = await response.json();
    if (!state.prefs.translation || state.prefs.translationLanguage !== lang) return;
    if (cacheRevision !== undefined && data.revision !== cacheRevision) {
      clearTranslationCache();
      queueTranslationRefresh();
    }
    cacheRevision = data.revision;
    for (const text of texts) translatedCache.set(text, Object.hasOwn(data.translations, text) ? data.translations[text] : null);
    updateTranslatedLabels();
    if (texts.length === 1024) queueTranslationRefresh();
    const track = queue[playing]?.track;
    if (!track || track !== current || !data.canGenerate) return;
    for (const source of new Set(sources)) {
      const text = source?.trim();
      const parts = titleParts(track);
      const isPart = parts.length === 2 && parts.includes(source);
      if (isPart && translatedCache.get(track.title.trim())) continue;
      if (!text || text.length > 300 || translatedCache.get(text) || attemptedTranslations.has(text) ||
          !/[\p{L}]/u.test(text) ||
          state.prefs.translationLanguage !== lang || !state.prefs.translation) continue;
      attemptedTranslations.add(text);
      try {
        const response = await post("/player/generate", {
          kind: "translation", lang: data.language || lang, text,
          composed: isPart ? [track.title, ...parts] : undefined,
        });
        const entry = await response.json();
        if (state.prefs.translationLanguage === lang && cacheRevision === data.revision) {
          translatedCache.set(text, entry.t);
          updateTranslatedLabels();
        }
      } catch { /* Cached metadata stays available when generation fails. */ }
    }
  } catch { /* Keep original labels while the cache is unavailable. */ }
}

function currentIntroMode() {
  return state.prefs.introAlways ? "always" : introOnce ? "once" : "off";
}

function renderResourceControls() {
  $("translation-toggle").setAttribute("aria-pressed", String(state.prefs.translation));
  const mode = currentIntroMode();
  const button = $("intro-mode");
  const label = { off: "讲解：关闭", once: "讲解：单次", always: "讲解：常开" }[mode];
  button.title = label;
  button.setAttribute("aria-label", label);
  button.setAttribute("aria-pressed", String(mode !== "off"));
}

function finishAutomaticIntro(resume) {
  introJob?.abort();
  introJob = undefined;
  autoNarration.pause();
  autoNarration.removeAttribute("src");
  const wasSpeaking = Boolean(autoSpeechUrl);
  if (autoSpeechUrl) URL.revokeObjectURL(autoSpeechUrl);
  autoSpeechUrl = undefined;
  const resumeMusic = resume && resumeAfterIntro && wasSpeaking;
  resumeAfterIntro = false;
  if (introOnce) {
    introOnce = false;
    renderResourceControls();
  }
  if (resumeMusic) playAudio();
}

async function introduceTrack() {
  const track = queue[playing]?.track;
  if (!track?.title || track.audiobook || (!introOnce && !state.prefs.introAlways)) return;
  introJob?.abort();
  const controller = new AbortController();
  introJob = controller;
  introMissRevision = undefined;
  const signal = controller.signal;
  let phase = "lookup";
  try {
    let response = await post("/player/resource-lookup", {
      lang: state.prefs.translationLanguage, work: workOf(track),
    }, signal);
    const data = await response.json();
    if (signal.aborted) return;
    let entry = data.intro;
    if (!entry?.complete && data.canGenerate) {
      response = await post("/player/generate", { kind: "intro", lang: state.prefs.translationLanguage, text: track.title, work: workOf(track) }, signal);
      entry = await response.json();
      if (signal.aborted) return;
    }
    if (!entry?.c) {
      introMissRevision = data.revision;
      if (introOnce) $("status").textContent = "这首曲目的讲解尚未同步";
      finishAutomaticIntro(false);
      return;
    }
    $("details-intro").textContent = entry.c;
    phase = "speech";
    const text = !introOnce && entry.work && entry.work === lastSpokenWork && entry.movement
      ? entry.movement : entry.c;
    response = await post("/player/speech", { text }, signal);
    const blob = await response.blob();
    if (signal.aborted) return;
    if (autoSpeechUrl) URL.revokeObjectURL(autoSpeechUrl);
    autoSpeechUrl = URL.createObjectURL(blob);
    autoNarration.src = autoSpeechUrl;
    resumeAfterIntro = !audio.paused;
    audio.pause();
    await autoNarration.play();
    if (!signal.aborted) lastSpokenWork = entry.work;
  } catch (error) {
    if (signal.aborted) return;
    if (phase === "speech") $("status").textContent = "可在「正在播放」查看讲解 · " + error.message;
    else if (introOnce) $("status").textContent = error.message;
    finishAutomaticIntro(true);
  }
}

autoNarration.onended = () => finishAutomaticIntro(true);
autoNarration.onerror = () => { if (autoSpeechUrl) finishAutomaticIntro(true); };
$("translation-toggle").onclick = () => {
  state.prefs.translation = !state.prefs.translation;
  persist();
  renderResourceControls();
  updateTranslatedLabels();
  queueTranslationRefresh();
};
$("intro-mode").onclick = () => {
  const mode = { off: "once", once: "always", always: "off" }[currentIntroMode()];
  state.prefs.introAlways = mode === "always";
  introOnce = mode === "once";
  if (mode === "off") finishAutomaticIntro(true);
  else if (!introJob) introduceTrack();
  persist();
  renderResourceControls();
};
async function refreshResourceVersion() {
  const waitingForIntro = state.prefs.introAlways && introMissRevision !== undefined;
  if (revisionRequest || (!state.prefs.translation && !waitingForIntro)) return;
  revisionRequest = true;
  try {
    const response = await fetchOk("/player/resource-version", { cache: "no-store", signal: AbortSignal.timeout(4000) });
    const version = await response.json();
    if (version !== cacheRevision) {
      cacheRevision = version;
      clearTranslationCache();
      queueTranslationRefresh();
    }
    if (waitingForIntro && version !== introMissRevision && !introJob) introduceTrack();
  } catch { /* The next poll will retry. */ }
  finally { revisionRequest = false; }
}

const sidebar = document.querySelector(".sidebar nav");
const groups = [...sidebar.querySelectorAll("details")];
let viewingDevice = "";
let resuming = true;
let pendingMediaResume;
let unresolvedPlayback;
let saveTimer;

function currentPane() {
  if (isBookView()) return $("book-collection");
  if ($("browse-collection").hidden) return document.querySelector(".table-view");
  return $("browse-collection").querySelector(".artist-albums") || $("browse-collection");
}

function playbackCheckpoint() {
  const current = queue[playing]?.track;
  if (!current) return unresolvedPlayback || null;
  const sources = [];
  const sourceIndices = new Map();
  const items = queue.map(({ track }) => {
    let index = sourceIndices.get(track.device);
    if (index === undefined) {
      index = sources.length;
      sourceIndices.set(track.device, index);
      sources.push({ device: track.device, host: track.host });
    }
    return [index, track.id];
  });
  return {
    current: { index: playing, key: current.key },
    sources, queue: items, order: playOrder,
    offset: pendingMediaResume?.offset ?? Math.max(0, audio.currentTime - bounds().start),
    paused: pendingMediaResume?.paused ?? (audio.paused && !resumeAfterIntro),
    completed,
  };
}

function viewCheckpoint() {
  const pane = currentPane();
  const browsing = !$("browse-collection").hidden;
  return {
    host: peer, device: viewingDevice, view, libraryView, artist: selectedArtist, album: selectedAlbum,
    artistSearch, playlist: activePlaylist, search: $("search").value, genre: $("genre").value,
    audiobook: $("audiobook-filter").value, bookRoot: $("book-root").value,
    bookItems: view === "books" ? bookItems : null, focused: focusedKey,
    page, albumPage, reading, top: reading ? bookScroll : pane.scrollTop, left: pane.scrollLeft,
    artistScroll: browsing ? document.querySelector(".artist-list")?.scrollTop ?? artistScroll : artistScroll,
    albumScroll: browsing ? pane.scrollTop : albumScroll,
    selected: [...selection.values()].map((track) => [track.device, track.id, track.unavailable ? track.key : ""]),
    sorts: sorts.map(rule => ({ ...rule })), albumSorts: albumSorts.map(rule => ({ ...rule })),
  };
}

function checkpoint() {
  const active = viewCheckpoint();
  const key = tabKey(active);
  return {
    ...active, sidebar: sidebar.scrollTop, groups: groups.map(group => group.open),
    tabs: [...tabs.values()].filter(tab => tabKey(tab) !== key),
    history: [...recentBooks.values()], playback: playbackCheckpoint(),
  };
}

function writeCheckpoint() {
  if (resuming) return;
  clearTimeout(saveTimer);
  saveTimer = undefined;
  try { saveSession(checkpoint()); }
  catch { $("status").textContent = "无法保存浏览状态和阅读进度，请检查本地存储空间"; }
}

function queueCheckpoint() {
  if (resuming || saveTimer !== undefined) return;
  saveTimer = setTimeout(writeCheckpoint, 1200);
}

async function resumeQueue(saved) {
  if (!saved) return;
  unresolvedPlayback = saved;
  await Promise.allSettled(saved.sources.map(async (source) => {
    if (!source || typeof source.device !== "string" || typeof source.host !== "string" ||
        deviceLibraries.has(source.device)) return;
    const host = discoveredPeers.find(({ id }) => id === source.device)?.address ?? source.host;
    const response = await fetchOk(resourceUrl("library", host, host ? { device: source.device, cached: "1" } : {}), {
      signal: AbortSignal.timeout(8000),
    });
    const snapshot = await response.json();
    if (Array.isArray(snapshot.music) && sourceId(snapshot, host) === source.device) {
      cacheLibrary(snapshot, host);
    }
  }));
  const resolved = [];
  const indexMap = new Map();
  for (const [index, ref] of saved.queue.entries()) {
    if (!Array.isArray(ref)) continue;
    const source = saved.sources[ref[0]];
    const catalog = deviceLibraries.get(source?.device);
    const track = index === saved.current.index
      ? catalog?.tracks.get(saved.current.key) : catalog?.byId.get(ref[1]);
    if (!track) continue;
    indexMap.set(index, resolved.length);
    resolved.push({ track, host: track.host });
  }
  const index = indexMap.get(saved.current.index);
  if (index === undefined) return;
  unresolvedPlayback = null;
  queue = resolved;
  const order = [...new Set(saved.order.map((entry) => indexMap.get(entry)).filter((entry) => entry !== undefined))];
  playOrder = order.length === queue.length ? order : queue.map((_, position) => position);
  playAt(index, {
    offset: Number.isFinite(saved.offset) ? Math.max(0, saved.offset) : 0,
    paused: saved.paused !== false,
    completed: saved.completed === true,
  });
}

function restoreTracks(saved) {
  selection.clear();
  for (const [device, id] of saved.selected) {
    const track = deviceLibraries.get(device)?.byId.get(id);
    if (track) selection.set(track.key, track);
  }
  focusedKey = saved.focused;
  filter(saved);
  if (activePlaylist && saved.selected.some(([, , key]) => key)) {
    for (const [, , key] of saved.selected) {
      const track = key && visible.find(entry => entry.key === key);
      if (track) selection.set(track.key, track);
    }
    if (selection.size) render();
  }
  const pane = currentPane();
  pane.scrollTop = saved.top;
  pane.scrollLeft = saved.left;
}

function restoreView(saved) {
  clearTimeout(bookTimer);
  bookRequest?.abort();
  closeReader();
  selection.clear();
  bookItems = null;
  page = 0;
  view = saved.view;
  libraryView = saved.libraryView;
  activePlaylist = state.playlists.some(({ id }) => id === saved.playlist) ? saved.playlist : "";
  if (!activePlaylist && libraryView === "playlist") libraryView = "songs";
  selectedArtist = saved.artist;
  selectedAlbum = saved.album;
  artistSearch = saved.artistSearch;
  artistScroll = saved.artistScroll;
  albumScroll = saved.albumScroll;
  albumPage = saved.albumPage;
  focusedKey = saved.focused;
  $("search").value = saved.search;
  sorts = saved.sorts.map(rule => ({ ...rule }));
  albumSorts.splice(0, albumSorts.length, ...saved.albumSorts.map(rule => ({ ...rule })));
  pruneSorts();
  const result = renderView(saved);
  if (activePlaylist) return resolvePlaylist();
  return result;
}

async function resumeSession(saved) {
  resuming = true;
  const defaultView = !saved;
  if (defaultView) {
    await loadLibrary();
    resuming = false;
    return;
  }
  for (const tab of saved.tabs) rememberTab(tab);
  for (const book of saved.history) recentBooks.set(bookKey(book), book);
  audio.pause();
  audio.removeAttribute("src");
  audio.load();
  queue = [];
  playing = -1;
  playOrder = [];
  pendingMediaResume = undefined;
  unresolvedPlayback = undefined;
  selection.clear();
  $("now-info").disabled = true;
  $("now-cover").disabled = true;
  translateLabel($("playing-title"), "");
  $("playing-artist").replaceChildren();
  setAlbumCover($("now-art"), null);
  renderResourceControls();
  progress();
  groups.forEach((group, index) => {
    if (saved.groups[index] !== undefined) group.open = saved.groups[index];
  });
  if (saved.host) await refreshPeers();
  const host = saved.host ? discoveredPeers.find(({ id }) => id === saved.device)?.address ?? saved.host : "";
  const loaded = await loadLibrary(host, { device: saved.device, restoring: true });
  if (!loaded && host) {
    // Retain the intended source even if there is no cached copy yet.
    peer = host;
    viewingDevice = saved.device;
  }

  await restoreView(saved);
  sidebar.scrollTop = saved.sidebar;
  await resumeQueue(saved.playback);
  resuming = false;
  writeCheckpoint();
  if (loaded && host && saved.device) {
    // The current view stays anchored while the desktop refreshes its cached catalog.
    fetchOk(resourceUrl("library", host, { device: saved.device }), { signal: AbortSignal.timeout(30000) })
      .then((response) => response.body?.cancel()).catch(() => {});
  }
}

window.addEventListener("pagehide", writeCheckpoint);
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "hidden") writeCheckpoint();
});
for (const event of ["input", "change", "scroll", "toggle"]) {
  document.addEventListener(event, queueCheckpoint, { capture: true, passive: true });
}
for (const event of ["timeupdate", "play", "pause", "seeked"]) audio.addEventListener(event, queueCheckpoint);

const desktopWindow = window.__TAURI_INTERNALS__;
if (desktopWindow?.metadata?.currentWindow?.label === "web-player") {
  document.documentElement.classList.add("desktop-player");
  const windowControls = $("window-controls");
  windowControls.hidden = false;
  const chrome = document.querySelector(".player-chrome");
  const maximize = windowControls.querySelector('[data-window-action="toggle_maximize"]');
  // Keep Tauri's single-press drag, but handle the second press before its
  // document listeners (mousedown on Windows/Linux, mouseup on macOS).
  for (const type of ["mousedown", "mouseup"]) {
    chrome.addEventListener(type, (event) => {
      if (event.button !== 0 || event.detail !== 2 || event.target.closest("button, input")) return;
      event.stopPropagation();
      if (type === "mousedown") {
        event.preventDefault();
        maximize.click();
      }
    });
  }
  const settings = $("settings");
  settings.parentElement.hidden = false;
  settings.onclick = async () => {
    try {
      await desktopWindow.invoke("plugin:player-settings|open_settings");
    } catch (error) {
      $("status").textContent = `无法打开设置 · ${error}`;
    }
  };
  for (const button of windowControls.querySelectorAll("[data-window-action]")) {
    button.addEventListener("click", () => {
      desktopWindow.invoke(`plugin:window|${button.dataset.windowAction}`).catch(console.error);
    });
  }
}

setupCollections();
applyPlaybackPreferences();
renderResourceControls();
setInterval(refreshResourceVersion, 5000);
const savedSession = loadSession();
resumeSession(savedSession).catch(() => {
  resuming = false;
  $("status").textContent = "未能完整恢复上次的位置";
});
if (!savedSession?.host) refreshPeers();
setInterval(refreshPeers, 5000);
