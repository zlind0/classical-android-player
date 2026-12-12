import assert from "node:assert/strict";
import test from "node:test";
import { decodeSession } from "../src-tauri/web/player-state.js";

test("sessions from before the shelf keep the active catalog and random book list", () => {
  const saved = decodeSession({
    device: "nas", view: "books", libraryView: "songs", bookRoot: "3",
    bookItems: [{ path: "a.epub", title: "A" }], top: 212,
  });
  assert.equal(saved.bookItems[0].path, "a.epub");
  assert.equal(saved.bookRoot, "3");
  assert.equal(saved.top, 212);
  assert.deepEqual(saved.tabs, []);
  assert.deepEqual(saved.history, []);
});

test("shelf, reading anchors, playlists and device-specific tabs survive session decoding", () => {
  const reading = { device: "nas", host: "nas:8080", path: "same.epub" };
  const session = decodeSession({
    view: "shelf", device: "local", reading,
    tabs: [
      { device: "local", libraryView: "artists", artist: "A", artistScroll: 423 },
      { device: "nas", libraryView: "artists", artist: "B", album: "live", albumPage: 2 },
      { device: "nas", libraryView: "playlist", playlist: "p1", search: "strings" },
      { device: "nas", libraryView: "playlist", playlist: "p2", page: 1 },
    ],
    history: [
      { ...reading, device: "local", host: "", point: { chapter: 1 } },
      { ...reading, point: { chapter: 3, fraction: 0.6, nodes: [8, 2], offset: 23 } },
    ],
  });
  assert.equal(session.view, "shelf");
  assert.equal(session.reading.device, "nas");
  assert.deepEqual(session.tabs.map(tab => tab.artist), ["A", "B", "", ""]);
  assert.equal(session.tabs[0].artistScroll, 423);
  assert.equal(session.tabs[1].albumPage, 2);
  assert.equal(session.tabs[2].search, "strings");
  assert.equal(session.tabs[3].page, 1);
  assert.deepEqual(session.history.map(book => book.point.chapter), [1, 3]);
  assert.deepEqual(session.history[1].point.nodes, [8, 2]);
  assert.deepEqual(decodeSession(JSON.parse(JSON.stringify(session))), session);
});
