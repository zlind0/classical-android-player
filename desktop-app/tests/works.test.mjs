import test from "node:test";
import assert from "node:assert/strict";
import { mergeAlbum, indexWorks, titleParts, workOf } from "../src-tauri/web/works.js";

test("translation and intro use the same album order and work titles", () => {
  const music = ["II. Largo", "I. Allegro", "III. Presto"].map((minor, i) => ({
    title: "Piano Sonata No. 3 - " + minor, artist: "A", album: "B", id: String(i), device: "host",
  }));
  indexWorks({ music, deviceId: "host" }, (a,b) => a.title.localeCompare(b.title));
  assert.deepEqual(titleParts(music[0]), ["Piano Sonata No. 3", "II. Largo"]);
  const work = workOf(music[0]);
  assert.equal(work.index, 1);
  assert.deepEqual(work.tracks.map(t => t.minor), ["I. Allegro", "II. Largo", "III. Presto"]);
  const singles = music.map(t => ({...t, mergeTitles: false}));
  indexWorks({ music: singles }, () => 0);
  assert.deepEqual(titleParts(singles[0]), [music[0].title]);
  assert.equal(workOf(singles[0]).tracks.length, 1);
});

test("ignore noise and repeated titles following Android default rules", () => {
  assert.deepEqual(mergeAlbum(["Bach A", "Bach B", "Bach C"]), []);
  assert.deepEqual(mergeAlbum(["Same work title", "Same work title"]), []);
  assert.deepEqual(mergeAlbum(["Bach - Suite One I", "Bach - Suite One II", "Bach - Prelude"]), [
    {start: 0, major: "Suite One", minors: ["I","II"]},
  ]);
});
