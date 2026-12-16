import test from "node:test";
import assert from "node:assert/strict";
import { initializeStore, restoreEvents, BACKUP_STORAGE_KEY } from "../bootstrap.js";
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


test("未知Thread・Work・Deliverable参照や重複Entity IDを含む履歴は拒否して元データを保持する", () => {
  const base = (type, payload, sequence = 1) => ({
    eventId:"e" + sequence, sequence, type,
    occurredAt:"2026-12-14T00:00:00Z", payload
  });
  const invalidCases = [
    [base("MESSAGE_ADDED", { threadId:"missing", messageId:"m1", sender:"A", body:"x" })],
    [base("WORK_STATUS_CHANGED", { workId:"missing", status:"done" })],
    [base("ACCEPTANCE_RECORDED", { deliverableId:"missing", result:"accepted" })],
    [
      base("THREAD_CREATED", { threadId:"t1", title:"A" }),
      base("THREAD_CREATED", { threadId:"t1", title:"B" }, 2)
    ],
    [
      base("THREAD_CREATED", { threadId:"t1", title:"A" }),
      base("WORK_CREATED", { workId:"w1", title:"W", assignee:"A", threadId:"missing" }, 2)
    ]
  ];
  for (const events of invalidCases) {
    const raw = JSON.stringify(events);
    const storage = memoryStorage(raw);
    const result = initializeStore(storage);
    assert.equal(result.store, null);
    assert.equal(result.reason, "invalid-data");
    assert.equal(result.raw, raw);
    assert.equal(storage.getItem(STORAGE_KEY), raw);
  }
});

test("既存の正常なイベント参照を含む履歴は読み込める", () => {
  const events = [
    { eventId:"e1", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{threadId:"t1",title:"A"} },
    { eventId:"e2", sequence:2, type:"MESSAGE_ADDED", occurredAt:"2026-12-14T00:01:00Z", payload:{threadId:"t1",messageId:"m1",sender:"A",body:"x"} },
    { eventId:"e3", sequence:3, type:"WORK_CREATED", occurredAt:"2026-12-14T00:02:00Z", payload:{workId:"w1",title:"W",assignee:"A",threadId:"t1"} },
    { eventId:"e4", sequence:4, type:"WORK_STATUS_CHANGED", occurredAt:"2026-12-14T00:03:00Z", payload:{workId:"w1",status:"done"} },
    { eventId:"e5", sequence:5, type:"DELIVERABLE_CREATED", occurredAt:"2026-12-14T00:04:00Z", payload:{deliverableId:"d1",title:"D",description:"",owner:"A",threadId:"t1"} },
    { eventId:"e6", sequence:6, type:"ACCEPTANCE_RECORDED", occurredAt:"2026-12-14T00:05:00Z", payload:{deliverableId:"d1",result:"accepted"} }
  ];
  const raw = JSON.stringify(events);
  const storage = memoryStorage(raw);
  const result = initializeStore(storage);
  assert.ok(result.store);
  assert.equal(result.store.getState().deliverables[0].acceptance, "accepted");
  assert.equal(storage.getItem(STORAGE_KEY), raw);
});


test("正常なPokke JSONは全履歴を検証し、置換前データをバックアップして復元する", () => {
  const original = JSON.stringify([{ eventId:"old", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{threadId:"old-thread",title:"old"} }]);
  const importedEvents = [{ eventId:"new", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-15T00:00:00Z", payload:{threadId:"new-thread",title:"new"} }];
  const storage = memoryStorage(original);
  const result = restoreEvents(storage, JSON.stringify({ format:"pokke-event-export-v1", exportedAt:"2026-12-16T00:00:00Z", events:importedEvents }));
  assert.equal(result.eventCount, 1);
  assert.equal(result.backupSaved, true);
  assert.equal(storage.getItem(BACKUP_STORAGE_KEY), original);
  assert.deepEqual(JSON.parse(storage.getItem(STORAGE_KEY)), importedEvents);
});

test("不正なJSONやイベント履歴は既存データを変更しない", () => {
  const original = "keep-me";
  const invalidImports = [
    "{broken",
    JSON.stringify({ format:"other", events:[] }),
    JSON.stringify({ format:"pokke-event-export-v1", events:[{ eventId:"e1", sequence:2 }] })
  ];
  for (const raw of invalidImports) {
    const storage = memoryStorage(original);
    assert.throws(() => restoreEvents(storage, raw));
    assert.equal(storage.getItem(STORAGE_KEY), original);
    assert.equal(storage.getItem(BACKUP_STORAGE_KEY), null);
  }
});

test("置換前データのバックアップに失敗したら本体を置換しない", () => {
  const original = "keep-me";
  const values = new Map([[STORAGE_KEY, original]]);
  const storage = {
    getItem(key) { return values.get(key) ?? null; },
    setItem(key, value) {
      if (key === BACKUP_STORAGE_KEY) throw new Error("quota");
      values.set(key, value);
    }
  };
  const validExport = JSON.stringify({
    format:"pokke-event-export-v1",
    events:[{ eventId:"e1", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-15T00:00:00Z", payload:{threadId:"t1",title:"T"} }]
  });
  assert.throws(() => restoreEvents(storage, validExport), /quota/);
  assert.equal(storage.getItem(STORAGE_KEY), original);
});

test("本体置換が失敗しても元データと退避バックアップを保持する", () => {
  const original = JSON.stringify([{ eventId:"old", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-14T00:00:00Z", payload:{threadId:"old-thread",title:"old"} }]);
  const values = new Map([[STORAGE_KEY, original]]);
  const storage = {
    getItem(key) { return values.get(key) ?? null; },
    setItem(key, value) {
      if (key === STORAGE_KEY) throw new Error("quota");
      values.set(key, value);
    }
  };
  const validExport = JSON.stringify({
    format:"pokke-event-export-v1",
    events:[{ eventId:"new", sequence:1, type:"THREAD_CREATED", occurredAt:"2026-12-15T00:00:00Z", payload:{threadId:"new-thread",title:"new"} }]
  });
  assert.throws(() => restoreEvents(storage, validExport), /quota/);
  assert.equal(storage.getItem(STORAGE_KEY), original);
  assert.equal(storage.getItem(BACKUP_STORAGE_KEY), original);
});
