import { unzipSync } from "./fflate.js";

const byId = id => document.getElementById(id);
const reader = byId("reader");
const paper = byId("paper");
const article = paper.querySelector("article");
const contents = byId("contents");
const speak = byId("read-aloud");
const bar = document.querySelector("main > .library-bar");
let request, publication, position, speech, origin, onProgress, onClose;
const images = new Map();

function decode(bytes) {
  try { return new TextDecoder("utf-8", { fatal: true }).decode(bytes); }
  catch { return new TextDecoder("gb18030").decode(bytes); }
}

function textBook(chapters) {
  return {
    spine: chapters.map((_, index) => String(index)),
    toc: chapters.map(({ title }, index) => ({ path: String(index), title })),
    render(index) {
      for (const line of chapters[index].text.split(/\r?\n/)) {
        if (!line.trim()) continue;
        const p = document.createElement("p");
        p.textContent = line;
        article.append(p);
      }
    },
  };
}

function resolve(base, href) {
  const url = new URL(href, new URL(base, "https://book.invalid/"));
  return { path: decodeURIComponent(url.pathname.slice(1)), anchor: decodeURIComponent(url.hash.slice(1)) };
}

// Rebuild only passive book markup. Never attach publisher scripts, styles or remote resources.
const allowed = new Set("p div section h1 h2 h3 h4 h5 h6 span b i em strong sup sub br hr blockquote pre code ul ol li figure figcaption table thead tbody tr td th ruby rt rp a".split(" "));
function epub(bytes) {
  let total = 0;
  const files = unzipSync(bytes, { filter(entry) {
    total += entry.originalSize;
    if (total > 256 * 1024 * 1024) throw Error("图书解压后超过 256 MB");
    return !entry.name.endsWith("/");
  } });
  function xml(path) {
    if (!Object.hasOwn(files, path)) throw Error("图书缺少文件 " + path);
    const source = decode(files[path]).replaceAll("&nbsp;", "&#160;");
    const doc = new DOMParser().parseFromString(source, "application/xml");
    if (doc.querySelector("parsererror")) throw Error("无法解析章节 " + path);
    return doc;
  }
  const opf = xml("META-INF/container.xml").querySelector("rootfile").getAttribute("full-path");
  const pkg = xml(opf);
  const manifest = new Map();
  const types = new Map();
  let nav, ncx;
  for (const item of pkg.querySelectorAll("manifest > item")) {
    const path = resolve(opf, item.getAttribute("href")).path;
    manifest.set(item.id, path);
    const mime = item.getAttribute("media-type");
    if (mime?.startsWith("image/")) types.set(path, mime);
    if (item.getAttribute("properties")?.split(/\s+/).includes("nav")) nav = path;
    if (item.getAttribute("media-type") === "application/x-dtbncx+xml") ncx = path;
  }
  const spine = [...pkg.querySelectorAll("spine > itemref")].map(item => manifest.get(item.getAttribute("idref"))).filter(Boolean);
  const toc = [];
  for (const path of [nav, ncx]) {
    if (!path || toc.length) continue;
    try {
      const doc = xml(path);
      const scope = path === nav ? [...doc.querySelectorAll("nav")].find(el => el.getAttribute("epub:type") === "toc") || doc.querySelector("nav") : doc;
      const entries = scope.querySelectorAll(path === nav ? "a[href], li > span" : "navPoint");
      for (const node of entries) {
        const href = path === nav
          ? node.getAttribute("href") || node.parentElement.querySelector("a[href]")?.getAttribute("href")
          : node.querySelector("content")?.getAttribute("src");
        if (!href) continue;
        const target = resolve(path, href);
        const title = (path === nav ? node : node.querySelector("navLabel"))?.textContent.trim();
        let level = 0;
        for (let parent = node.parentElement; parent && parent !== scope; parent = parent.parentElement) {
          if (parent.localName === (path === nav ? "li" : "navPoint")) level++;
        }
        if (title && spine.includes(target.path)) toc.push({ ...target, title, level });
      }
    } catch { /* A damaged optional index should not prevent reading the spine. */ }
  }
  function render(index) {
    const path = spine[index];
    const doc = xml(path);
    article.lang = doc.documentElement.getAttribute("xml:lang") || pkg.querySelector("language")?.textContent.trim() || "";
    function append(parent, node) {
      if (node.nodeType === Node.TEXT_NODE) return parent.append(node.data);
      if (node.nodeType !== Node.ELEMENT_NODE) return;
      const tag = node.localName.toLowerCase();
      if (["script", "style", "iframe", "object", "noscript"].includes(tag)) return;
      if (tag === "img" || tag === "image") {
        const src = node.getAttribute("src") || node.getAttribute("href") || node.getAttribute("xlink:href");
        if (!src) return;
        const key = resolve(path, src).path;
        if (!Object.hasOwn(files, key)) return;
        if (!images.has(key)) images.set(key, URL.createObjectURL(new Blob([files[key]], {
          type: types.get(key) || ({
            svg: "image/svg+xml", png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg",
            webp: "image/webp", gif: "image/gif", avif: "image/avif",
          })[key.split(".").at(-1).toLowerCase()],
        })));
        const image = new Image();
        image.alt = node.getAttribute("alt") || "";
        image.src = images.get(key);
        parent.append(image);
        return;
      }
      const el = document.createElement(allowed.has(tag) ? tag : "span");
      if (node.id) el.dataset.anchor = node.id;
      if (tag === "a" && node.hasAttribute("href")) {
        const target = resolve(path, node.getAttribute("href"));
        if (spine.includes(target.path)) {
          el.href = "#";
          el.onclick = event => { event.preventDefault(); show(spine.indexOf(target.path), target.anchor); };
        }
      }
      parent.append(el);
      for (const child of node.childNodes) append(el, child);
    }
    const body = doc.querySelector("body") || doc.documentElement;
    for (const child of body.childNodes) append(article, child);
  }
  return { spine, toc, render };
}

function speechState(active, label) {
  speak.setAttribute("aria-pressed", String(active));
  speak.setAttribute("aria-label", label);
  speak.title = label;
}

function stop() {
  if (speech) {
    speech = null;
    window.speechSynthesis.cancel();
  }
  speechState(false, "朗读本章");
}

function clearPage() {
  stop();
  readingPoint = null;
  anchors.clear();
  article.style.transform = "";
  byId("page-count").textContent = "";
  article.replaceChildren();
  article.removeAttribute("lang");
  for (const url of images.values()) URL.revokeObjectURL(url);
  images.clear();
}

const spread = byId("spread");
const dialog = byId("toc");
const previous = byId("prev-page");
const nextPage = byId("next-page");
let page = 0, pages = 1, stride = 1, columns = 1;
let targetAnchor, endOfChapter, readingPoint;
const anchors = new Map();

function pageOf(element) {
  const rect = element.getClientRects()[0];
  return rect ? Math.floor((rect.left - article.getBoundingClientRect().left + 1) / stride) : 0;
}

// Keep a live character range across font, image and window size changes.
function firstVisibleText() {
  const rect = spread.getBoundingClientRect();
  const x = rect.left + 3, y = rect.top + 14;
  const caret = document.caretPositionFromPoint?.(x, y);
  const range = caret ? document.createRange() : document.caretRangeFromPoint?.(x, y);
  if (caret) range.setStart(caret.offsetNode, caret.offset);
  if (!range || !article.contains(range.startContainer) || pageOf(range) !== page) return null;
  return range;
}

// A DOM path and text offset survive reflow. Keep a relative page as a
// fallback for image-only pages or a book that has since changed.
function readingPosition() {
  const nodes = [];
  for (let node = readingPoint?.startContainer; node && node !== article; node = node.parentNode) {
    nodes.unshift(Array.prototype.indexOf.call(node.parentNode.childNodes, node));
  }
  return { chapter: position, nodes, offset: readingPoint?.startOffset || 0,
    fraction: page / pages, anchor: targetAnchor, end: endOfChapter };
}

function restorePoint(point) {
  if (!point?.nodes?.length) return null;
  const node = point.nodes.reduce((parent, i) => parent?.childNodes[i], article);
  if (!node || point.offset > (node.length ?? node.childNodes.length)) return null;
  const range = document.createRange();
  range.setStart(node, point.offset);
  range.collapse(true);
  return range;
}

function paginate() {
  if (!publication || reader.hidden || !spread.clientWidth) return;
  const fraction = page / pages;
  columns = spread.clientWidth >= 840 ? 2 : 1;
  paper.dataset.columns = columns;
  // WebKit can retain the previous column gap after a resize. Rebuild
  // the columns when the two margins at the spine change.
  const columnGap = columns === 2
    ? 2 * parseFloat(getComputedStyle(paper).paddingLeft) + "px"
    : "";
  if (article.style.columnGap !== columnGap) {
    article.style.columnCount = "auto";
    void article.offsetWidth;
    article.style.columnGap = columnGap;
    article.style.columnCount = "";
  }
  const width = article.getBoundingClientRect().width;
  const gap = parseFloat(getComputedStyle(article).columnGap);
  stride = width + gap;
  const count = Math.max(1, Math.round((article.scrollWidth + gap) / stride * columns));
  pages = Math.ceil(count / columns);
  const target = anchors.get(targetAnchor) || readingPoint;
  page = endOfChapter ? pages - 1 : target ? pageOf(target) : Math.floor(fraction * pages + 1e-6);
  page = Math.min(pages - 1, Math.max(0, page));
  article.style.transform = 'translateX(' + (-page * stride) + 'px)';
  if (!target && !endOfChapter && page > 0) readingPoint = firstVisibleText();
  onProgress?.(readingPosition());
  previous.disabled = position === 0 && page === 0;
  nextPage.disabled = position === publication.spine.length - 1 && page === pages - 1;
  const first = page * columns + 1;
  const last = Math.min(first + columns - 1, count);
  byId("page-count").textContent = "本章 " + first + (last > first ? "–" + last : "") + " / " + count;
}
new ResizeObserver(paginate).observe(spread);
article.addEventListener("load", paginate, true);
document.fonts.addEventListener("loadingdone", paginate);

const smaller = byId("font-down");
const larger = byId("font-up");
function resizeText(delta) {
  const size = Math.max(13, Math.min(35, parseFloat(getComputedStyle(article).fontSize) + delta));
  article.style.fontSize = size + "px";
  smaller.disabled = size === 13;
  larger.disabled = size === 35;
  paginate();
}
smaller.onclick = () => resizeText(-2);
larger.onclick = () => resizeText(2);

function turn(direction) {
  if (!publication || (direction < 0 ? previous : nextPage).disabled) return;
  const dest = page + direction;
  if (dest < 0 || dest >= pages) return show(position + direction, null, direction < 0);
  readingPoint = null;
  targetAnchor = null;
  endOfChapter = false;
  page = dest;
  paginate();
  paper.focus({ preventScroll: true });
}
previous.onclick = () => turn(-1);
nextPage.onclick = () => turn(1);
document.addEventListener("keydown", event => {
  if (reader.hidden || dialog.open || event.defaultPrevented || event.altKey || event.metaKey || event.ctrlKey ||
      event.target.closest("input, textarea, select, dialog, .toggle-group, [contenteditable]")) return;
  const direction = { ArrowLeft: -1, PageUp: -1, ArrowRight: 1, PageDown: 1 }[event.key];
  if (direction) {
    event.preventDefault();
    turn(direction);
  }
});

function show(index, anchor, last = false, saved) {
  clearPage();
  position = index;
  page = 0;
  targetAnchor = anchor;
  endOfChapter = last;
  try { publication.render(index); }
  catch (error) { article.textContent = error.message; }
  if (saved) {
    readingPoint = restorePoint(saved);
    page = saved.fraction;
    pages = 1;
  }
  for (const element of article.querySelectorAll("[data-anchor]")) anchors.set(element.dataset.anchor, element);
  paginate();
  paper.focus({ preventScroll: true });
  speak.disabled = !window.speechSynthesis || !article.innerText.trim();
  speak.title = window.speechSynthesis ? "朗读本章" : "当前系统不支持语音合成";
}

speak.onclick = () => {
  if (speech) return stop();
  const chinese = /\p{Script=Han}/u.test(article.textContent);
  const chunks = article.innerText.match(/[^。！？.!?\n]{1,150}[。！？.!?]?|[。！？.!?]+/gu) || [];
  let index = 0;
  function next() {
    if (index === chunks.length) return stop();
    const line = new SpeechSynthesisUtterance(chunks[index++]);
    speech = line;
    if (article.lang) line.lang = article.lang;
    else if (chinese) line.lang = "zh-CN";
    line.onend = () => { if (speech === line) next(); };
    line.onerror = () => {
      if (speech !== line) return;
      stop();
      speechState(false, "朗读失败，重试");
    };
    window.speechSynthesis.speak(line);
  }
  speechState(true, "停止朗读");
  next();
};
// Match the mobile reader's adaptive expansion and reveal the entire current branch.
function openContents() {
  const { spine, toc } = publication;
  const stack = [];
  let active = 0, selected;
  for (const [i, item] of toc.entries()) {
    while (stack.length && stack.at(-1).level >= item.level) stack.pop();
    item.parent = stack.at(-1);
    item.depth = stack.length;
    stack.push(item);
    const chapter = spine.indexOf(item.path);
    const anchor = anchors.get(item.anchor);
    if (chapter < position || (chapter === position && (!anchor || pageOf(anchor) <= page))) active = i;
    if (chapter === position && item.anchor && item.anchor === targetAnchor) selected = i;
  }
  active = selected ?? active;
  let depth = 6;
  while (depth && toc.filter(item => item.depth <= depth).length > 200) depth--;
  for (const item of toc) item.expanded = item.depth < depth;
  for (let item = toc[active]; item; item = item.parent) item.expanded = true;
  for (let i = active + 1; i < toc.length && toc[i].depth > toc[active].depth; i++) toc[i].expanded = true;
  const list = byId("toc-list");
  function render() {
    const rows = document.createDocumentFragment();
    for (const [i, item] of toc.entries()) {
      item.visible = !item.parent || (item.parent.visible && item.parent.expanded);
      if (!item.visible) continue;
      const row = document.createElement("div");
      row.className = "toc-row";
      row.style.setProperty("--depth", item.depth);
      row.toggleAttribute("data-root", !item.depth);
      if (i === active) row.setAttribute("aria-current", "location");
      const toggle = document.createElement("button");
      toggle.disabled = toc[i + 1]?.parent !== item;
      toggle.textContent = item.expanded ? "▾" : "▸";
      toggle.setAttribute("aria-expanded", String(item.expanded));
      toggle.setAttribute("aria-label", (item.expanded ? "折叠" : "展开") + item.title);
      toggle.onclick = () => {
        item.expanded = !item.expanded;
        const offset = list.scrollTop;
        render();
        list.scrollTop = offset;
        list.children[visibleIndex].firstChild.focus({ preventScroll: true });
      };
      const visibleIndex = rows.childElementCount;
      const jump = document.createElement("button");
      jump.textContent = item.title || "第 " + (i + 1) + " 节";
      jump.onclick = () => {
        dialog.close();
        show(spine.indexOf(item.path), item.anchor);
      };
      row.append(toggle, jump);
      rows.append(row);
    }
    list.replaceChildren(rows);
  }
  for (const expanded of [true, false]) {
    byId(expanded ? "expand-all" : "collapse-all").onclick = () => {
      for (const item of toc) item.expanded = expanded;
      render();
    };
  }
  render();
  dialog.showModal();
  list.querySelector("[aria-current]")?.scrollIntoView({ block: "center" });
}
contents.onclick = openContents;
byId("toc-close").onclick = () => dialog.close();

function ToggleGroup(group, select) {
  const buttons = [...group.querySelectorAll("button")];
  for (const [index, button] of buttons.entries()) {
    button.onclick = event => {
      for (const option of buttons) {
        option.setAttribute("aria-pressed", String(button === option));
        option.tabIndex = button === option ? 0 : -1;
      }
      select(button);
      if (event.detail) paper.focus({ preventScroll: true });
    };
    button.onkeydown = event => {
      if (!["ArrowLeft", "ArrowRight"].includes(event.key)) return;
      event.preventDefault();
      const option = buttons[(index + (event.key === "ArrowRight" ? 1 : -1) + buttons.length) % buttons.length];
      option.focus();
      option.click();
    };
  }
  buttons[0].click();
}
ToggleGroup(reader.querySelector(".toggle-group"), button => { paper.dataset.color = button.dataset.paper; });

export function closeReader() {
  if (reader.hidden) return;
  dialog.close();
  byId("toc-list").replaceChildren();
  byId("expand-all").onclick = byId("collapse-all").onclick = null;
  request.abort();
  clearPage();
  publication = null;
  byId("save-book").hidden = true;
  byId("save-book").removeAttribute("href");
  reader.hidden = true;
  bar.hidden = false;
  byId("book-collection").hidden = false;
  origin?.focus({ preventScroll: true });
  const closed = onClose;
  onProgress = onClose = null;
  closed?.();
}
byId("shelf-back").onclick = closeReader;
reader.onkeydown = event => {
  if (!dialog.open && event.key === "Escape") closeReader();
  if (event.target === paper && event.code === "Space") event.stopPropagation();
};

export async function openReader(title, path, url, options) {
  closeReader();
  onProgress = options.onProgress;
  onClose = options.onClose;
  const back = byId("shelf-back");
  back.title = "返回" + options.back;
  back.setAttribute("aria-label", back.title);
  origin = document.activeElement;
  request = new AbortController();
  const { signal } = request;
  bar.hidden = byId("book-collection").hidden = true;
  reader.hidden = false;
  byId("reading-title").textContent = title;
  contents.disabled = speak.disabled = previous.disabled = nextPage.disabled = true;
  article.textContent = "正在打开图书…";
  try {
    const mobi = /\.(mobi|azw3?)$/i.test(path);
    const response = await fetch(mobi ? url + "&reader=1" : url, { signal });
    if (!response.ok) throw Error("无法读取图书，请检查文件是否可用或受保护");
    const bytes = new Uint8Array(await response.arrayBuffer());
    if (signal.aborted) return;
    if (mobi) publication = textBook(JSON.parse(decode(bytes)));
    else if (/\.txt$/i.test(path)) {
      const parts = decode(bytes).split(/(?=^第[一二三四五六七八九十百千万零〇两\d]+[章节卷回])/mu);
      publication = textBook(parts.map(text => ({ title: text.trim().split("\n", 1)[0].slice(0, 48), text })));
    } else publication = epub(bytes);
    const { spine, toc } = publication;
    if (!spine.length) throw Error("没有可阅读的章节");
    if (!toc.length) spine.forEach((path, i) => toc.push({ path, title: "第 " + (i + 1) + " 节" }));
    for (const item of toc) item.level ??= 0;
    contents.disabled = false;
    const saved = options.point;
    if (saved && saved.chapter < spine.length) show(saved.chapter, saved.anchor, saved.end, saved);
    else show(0);
    byId("save-book").href = url;
    byId("save-book").download = path.split(/[\\/]/).at(-1);
    byId("save-book").hidden = false;
  } catch (error) {
    if (!signal.aborted) {
      publication = null;
      article.textContent = "打开失败 · " + error.message;
    }
  }
}
