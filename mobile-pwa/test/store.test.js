import test from "node:test";
import assert from "node:assert/strict";
import { createId, createStore, projectEvents, seedStore, STORAGE_KEY } from "../store.js";

function makeStore() {
  const values = new Map();
  const storage = {
    getItem: key => values.has(key) ? values.get(key) : null,
    setItem: (key, value) => values.set(key, value),
    removeItem: key => values.delete(key)
  };
  let id = 0;
  let time = 0;
  return { store:createStore(storage, { idFactory:() => "id-" + (++id), now:() => new Date(1700000000000 + time++ * 1000).toISOString() }), storage };
}

test("イベントを追記し、連番を維持する", () => {
  const { store, storage } = makeStore();
  const first = store.createThread("設計相談", "MVP");
  store.addMessage(first.payload.threadId, "自分", "確認したい");
  const events = store.readEvents();
  assert.equal(events.length, 2);
  assert.deepEqual(events.map(x => x.sequence), [1, 2]);
  assert.equal(JSON.parse(storage.getItem(STORAGE_KEY)).length, 2);
});

test("イベントからスレッドとメッセージを再構築する", () => {
  const { store } = makeStore();
  const thread = store.createThread("画面構成");
  store.addMessage(thread.payload.threadId, "自分", "受信箱を確認");
  const state = store.getState();
  assert.equal(state.threads[0].title, "画面構成");
  assert.equal(state.threads[0].messages[0].body, "受信箱を確認");
});

test("作業状態はイベントから更新される", () => {
  const { store } = makeStore();
  const work = store.createWork("操作確認", "自分");
  store.changeWorkStatus(work.payload.workId, "done");
  assert.equal(store.getState().works[0].status, "done");
  assert.equal(store.readEvents().length, 2);
});

test("資料の受入判断を履歴として保持する", () => {
  const { store } = makeStore();
  const doc = store.createDeliverable("画面案", "確認用", "自分");
  store.recordAcceptance(doc.payload.deliverableId, "accepted", "条件を満たす");
  const state = store.getState();
  assert.equal(state.deliverables[0].acceptance, "accepted");
  assert.equal(state.deliverables[0].acceptanceNote, "条件を満たす");
  assert.equal(store.readEvents().length, 2);
});

test("未対応イベントは拒否する", () => {
  const { store } = makeStore();
  assert.throws(() => store.append("AI_DISPATCH_REQUESTED", {}), /未対応/);
});

test("既存イベントを上書きせず追記で保存する", () => {
  const { store, storage } = makeStore();
  store.createThread("A");
  const before = storage.getItem(STORAGE_KEY);
  store.createThread("B");
  const after = JSON.parse(storage.getItem(STORAGE_KEY));
  assert.equal(JSON.parse(before).length, 1);
  assert.equal(after.length, 2);
  assert.equal(after[0].payload.title, "A");
  assert.equal(after[1].payload.title, "B");
});

test("破損した保存データは黙って初期化せずエラーにする", () => {
  const { store, storage } = makeStore();
  storage.setItem(STORAGE_KEY, "{bad-json");
  assert.throws(() => store.readEvents());
});

test("イベント投影は入力配列を変更しない", () => {
  const { store } = makeStore();
  store.createThread("A");
  const events = store.readEvents();
  const original = JSON.stringify(events);
  projectEvents(events);
  assert.equal(JSON.stringify(events), original);
});

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

test("randomUUID が無い環境（LAN内HTTP等）でもUUID形式のIDを生成する", () => {
  // 非セキュアコンテキストでは crypto はあっても randomUUID が無い。
  const insecureCrypto = {
    getRandomValues: array => { for (let i = 0; i < array.length; i++) array[i] = (i * 37 + 11) % 256; return array; }
  };
  assert.match(createId(insecureCrypto), UUID_PATTERN);
});

test("crypto 自体が使えない環境でもIDが重複しない", () => {
  const originalRandom = Math.random;
  const originalNow = Date.now;
  Math.random = () => 0;
  Date.now = () => 1700000000000;
  try {
    const ids = new Set(Array.from({ length: 1000 }, () => createId(null)));
    assert.equal(ids.size, 1000);
    for (const id of ids) assert.match(id, UUID_PATTERN);
  } finally {
    Math.random = originalRandom;
    Date.now = originalNow;
  }
});

test("randomUUID が無い環境でも初期データ登録が完了する", () => {
  const original = globalThis.crypto;
  Object.defineProperty(globalThis, "crypto", {
    value: { getRandomValues: array => { for (let i = 0; i < array.length; i++) array[i] = Math.floor(Math.random() * 256); return array; } },
    configurable: true
  });
  try {
    const values = new Map();
    const storage = { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, v), removeItem: k => values.delete(k) };
    const store = createStore(storage);
    seedStore(store);
    const events = store.readEvents();
    assert.ok(events.length > 0);
    const ids = events.map(e => e.eventId);
    assert.equal(new Set(ids).size, ids.length);
    for (const id of ids) assert.match(id, UUID_PATTERN);
    assert.ok(store.getState().threads.length > 0);
  } finally {
    Object.defineProperty(globalThis, "crypto", { value: original, configurable: true });
  }
});

test("既存イベントは変更せず、新規IDも既存IDと重複しない", () => {
  const { store, storage } = makeStore();
  const existing = [{
    eventId: "11111111-1111-4111-8111-111111111111", sequence: 1, type: "THREAD_CREATED",
    occurredAt: "2026-12-13T00:00:00.000Z",
    payload: { threadId: "22222222-2222-4222-8222-222222222222", title: "既存", topic: "" }
  }];
  storage.setItem(STORAGE_KEY, JSON.stringify(existing));
  const created = store.createThread("新規");
  const events = store.readEvents();
  assert.deepEqual(events[0], existing[0]);
  assert.notEqual(created.eventId, existing[0].eventId);
  assert.notEqual(created.payload.threadId, existing[0].payload.threadId);
  assert.equal(store.getState().threads.length, 2);
});


test("スレッド一覧は最終メッセージ時刻の新しい順に並ぶ", () => {
  const { store } = makeStore();
  const older = store.createThread("先に作成");
  const newer = store.createThread("後に作成");
  store.addMessage(older.payload.threadId, "自分", "後から更新");
  const ids = store.getState().threads.map(x => x.id);
  assert.equal(ids[0], older.payload.threadId);
  assert.equal(ids[1], newer.payload.threadId);
  assert.ok(store.getState().threads[0].lastActivityAt > store.getState().threads[1].lastActivityAt);
});

test("Activity表示文言は内部enum値を露出しない", () => {
  const { store } = makeStore();
  const work = store.createWork("テスト作業", "自分");
  store.changeWorkStatus(work.payload.workId, "interrupted");
  const doc = store.createDeliverable("テスト資料", "説明", "自分");
  store.recordAcceptance(doc.payload.deliverableId, "pending");
  const texts = store.getState().activities.map(x => x.text).join(" ");
  assert.match(texts, /中断中/);
  assert.match(texts, /確認待ち/);
  assert.doesNotMatch(texts, /interrupted|pending/);
});
