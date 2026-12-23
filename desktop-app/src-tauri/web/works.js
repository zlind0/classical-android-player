// Keep in step with lib-titlemerge's default noise threshold and greedy grouping.
function overlap(left, right) {
  let n = 0;
  while (n < left.length && n < right.length && left[n].toLowerCase() === right[n].toLowerCase()) n++;
  return n;
}

export function mergeAlbum(titles) {
  if (titles.length < 2) return [];
  const raw = titles.map(title => title.trim().split(/\s+/).filter(word => /[\p{L}\p{Nd}]/u.test(word)));
  const noise = new Set();
  const counts = [];
  for (const words of raw) words.forEach((word, i) => {
    const position = counts[i] ??= { total: 0, words: new Map() };
    position.total++;
    const key = word.toLowerCase();
    position.words.set(key, (position.words.get(key) || 0) + 1);
  });
  for (const { total, words } of counts) {
    if (total >= 3) for (const [word, count] of words) if (count * 2 > total) noise.add(word);
  }
  const global = raw.reduce((prefix, words) => prefix.slice(0, overlap(prefix, words)));
  function greedy(rows) {
    const groups = [];
    for (let i = 0; i + 1 < rows.length; i++) {
      const n = overlap(rows[i], rows[i + 1]);
      if (!n) continue;
      let end = i + 2;
      while (end < rows.length && overlap(rows[i], rows[end]) >= n) end++;
      const major = rows[i].slice(0, n);
      const solid = major.filter(w => !noise.has(w.toLowerCase())).length;
      if (n <= 2 && solid < 2 && !(solid && (end - i) * 2 >= rows.length)) continue;
      const group = rows.slice(i, end);
      if (group.some(words => words.length <= n)) continue;
      groups.push({ start: i, major, minors: group.map(words => words.slice(n).join(" ")) });
      i = end - 1;
    }
    return groups;
  }
  let groups = greedy(raw);
  if (global.length && raw.every(words => words.length > global.length)) {
    const stripped = greedy(raw.map(words => words.slice(global.length)));
    const score = rows => rows.reduce((sum, { major, minors }) =>
      sum + (major.length - overlap(major, global)) * minors.length, 0);
    if (score(stripped) > score(groups)) groups = stripped;
  }
  return groups.map(({ start, major, minors }) => {
    const drop = global.length <= 2 && global.length < major.length
      ? Math.min(overlap(major, global), major.length - 2) : 0;
    return { start, major: major.slice(drop).join(" "), minors };
  });
}

// Keep groups out of serialized playlists and sessions.
const works = new WeakMap();
function metadata({ id, title, artist, album }, minor = "") {
  return { id: String(id), title: title || String(id), artist: artist || "", album: album || "", minor };
}

export function indexWorks(snapshot, compare) {
  const albums = new Map();
  for (const track of snapshot.music) {
    const key = track.albumId || JSON.stringify([track.artist, track.album]);
    if (!albums.has(key)) albums.set(key, []);
    albums.get(key).push(track);
  }
  for (const album of albums.values()) {
    if (album.length < 2 || album.some(t => t.mergeTitles === false)) continue;
    album.sort((a,b) => compare(a,b,snapshot.musicPathOrder));
    for (const { start, major, minors } of mergeAlbum(album.map(t => t.title || t.id))) {
      const tracks = minors.map((minor, i) => metadata(album[start + i], minor));
      minors.forEach((_, index) => works.set(album[start + index], { device: snapshot.deviceId || "", major, tracks, index }));
    }
  }
}

export function workOf(track) {
  return works.get(track) || { device: track.device, major: track.title.trim(), tracks: [metadata(track)], index: 0 };
}

export function titleParts(track) {
  const work = works.get(track);
  if (!work) return [track.title];
  const parts = [work.major, work.tracks[work.index].minor];
  return parts.every(text => text.length <= 300 && /\p{L}/u.test(text)) ? parts : [track.title];
}
