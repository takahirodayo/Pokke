import test from "node:test";
import assert from "node:assert/strict";
import { createStore, projectEvents, STORAGE_KEY } from "../store.js";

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
