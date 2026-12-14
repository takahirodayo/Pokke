import test from "node:test";
import assert from "node:assert/strict";
import { initializeStore } from "../bootstrap.js";
import { STORAGE_KEY } from "../store.js";

function memoryStorage(initial = null) {
  const values = new Map();
  if (initial !== null) values.set(STORAGE_KEY, initial);
  return {
    values,
    getItem(key) { return values.has(key) ? values.get(key) : null; },
    setItem(key, value) { values.set(key, value); },
    removeItem(key) { values.delete(key); }
  };
}

test("正常な空ストアは初期化される", () => {
  const storage = memoryStorage();
  const result = initializeStore(storage);
  assert.ok(result.store);
  assert.equal(result.reason, null);
  assert.ok(result.store.readEvents().length > 0);
});

test("不正JSONは元データを保持して初期化を停止する", () => {
  const raw = "{broken-json";
  const storage = memoryStorage(raw);
  const result = initializeStore(storage);
  assert.equal(result.store, null);
  assert.equal(result.reason, "invalid-data");
  assert.equal(result.raw, raw);
  assert.equal(storage.getItem(STORAGE_KEY), raw);
});

test("配列以外のJSONは元データを保持して初期化を停止する", () => {
  const raw = JSON.stringify({ events:[] });
  const storage = memoryStorage(raw);
  const result = initializeStore(storage);
  assert.equal(result.store, null);
  assert.equal(result.reason, "invalid-data");
  assert.equal(storage.getItem(STORAGE_KEY), raw);
});

test("ストレージ読み取り例外では書き込みもseedも行わない", () => {
  let writes = 0;
  const storage = {
    getItem() { throw new Error("blocked"); },
    setItem() { writes++; }
  };
  const result = initializeStore(storage);
  assert.equal(result.store, null);
  assert.equal(result.reason, "storage-read");
  assert.equal(result.raw, null);
  assert.equal(writes, 0);
});

test("初期seedの保存失敗では部分イベントを残さず初期化エラーにする", () => {
  const values = new Map();
  let writes = 0;
  const storage = {
    getItem(key) { return values.get(key) ?? null; },
    setItem(key, value) {
      writes++;
      throw new Error("quota");
    }
  };
  const result = initializeStore(storage);
  assert.equal(result.store, null);
  assert.equal(result.reason, "initialization");
  assert.equal(result.raw, null);
  assert.equal(values.has(STORAGE_KEY), false);
  assert.equal(writes, 1);
});

test("既存イベントがある場合は内容を変更しない", () => {
  const raw = JSON.stringify([{ eventId:"e1", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{ threadId:"t1", title:"existing" } }]);
  const storage = memoryStorage(raw);
  const result = initializeStore(storage);
  assert.ok(result.store);
  assert.equal(storage.getItem(STORAGE_KEY), raw);
});


test("通常操作のsetItem失敗は既存データを変更せず例外として通知する", () => {
  const raw = JSON.stringify([{ eventId:"e1", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{ threadId:"t1", title:"existing" } }]);
  const values = new Map([[STORAGE_KEY, raw]]);
  const storage = {
    getItem(key) { return values.get(key) ?? null; },
    setItem() { throw new Error("quota"); }
  };
  const result = initializeStore(storage);
  assert.ok(result.store);
  assert.throws(() => result.store.createThread("new"), /quota/);
  assert.equal(storage.getItem(STORAGE_KEY), raw);
});


test("イベント配列内の不正なレコードを検出し元データを保持する", () => {
  const raw = JSON.stringify([null]);
  const storage = memoryStorage(raw);
  const result = initializeStore(storage);
  assert.equal(result.store, null);
  assert.equal(result.reason, "invalid-data");
  assert.equal(result.raw, raw);
  assert.equal(storage.getItem(STORAGE_KEY), raw);
});

test("空文字の保存値を空ストアとして上書きしない", () => {
  const raw = "";
  const storage = memoryStorage(raw);
  const result = initializeStore(storage);
  assert.equal(result.store, null);
  assert.equal(result.reason, "invalid-data");
  assert.equal(result.raw, raw);
  assert.equal(storage.getItem(STORAGE_KEY), raw);
});

test("イベント連番の欠落・重複ID・未知イベントを拒否する", () => {
  const invalidCases = [
    [{ eventId:"e1", sequence:2, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{threadId:"t1",title:"x"} }],
    [
      { eventId:"e1", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{threadId:"t1",title:"x"} },
      { eventId:"e1", sequence:2, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{threadId:"t2",title:"y"} }
    ],
    [{ eventId:"e1", sequence:1, type:"UNKNOWN", occurredAt:"2026-12-14T00:00:00Z", payload:{} }]
  ];
  for (const events of invalidCases) {
    const raw = JSON.stringify(events);
    const storage = memoryStorage(raw);
    const result = initializeStore(storage);
    assert.equal(result.reason, "invalid-data");
    assert.equal(storage.getItem(STORAGE_KEY), raw);
  }
});


test("既存の空イベント配列は自動seedで上書きしない", () => {
  const raw = "[]";
  const storage = memoryStorage(raw);
  const result = initializeStore(storage);
  assert.ok(result.store);
  assert.equal(storage.getItem(STORAGE_KEY), raw);
  assert.equal(result.store.readEvents().length, 0);
});
