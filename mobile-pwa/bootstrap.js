import { createStore, seedStore, STORAGE_KEY } from "./store.js";

const EVENT_RULES = {
  THREAD_CREATED: p => typeof p.threadId === "string" && typeof p.title === "string" && (p.topic === undefined || typeof p.topic === "string"),
  MESSAGE_ADDED: p => ["threadId","messageId","sender","body"].every(k => typeof p[k] === "string"),
  WORK_CREATED: p => ["workId","title","assignee"].every(k => typeof p[k] === "string") && (p.threadId == null || typeof p.threadId === "string"),
  WORK_STATUS_CHANGED: p => typeof p.workId === "string" && ["todo","doing","interrupted","done","cancelled"].includes(p.status),
  DELIVERABLE_CREATED: p => ["deliverableId","title","description","owner"].every(k => typeof p[k] === "string") && (p.threadId == null || typeof p.threadId === "string"),
  ACCEPTANCE_RECORDED: p => typeof p.deliverableId === "string" && ["pending","accepted","rejected","blocked"].includes(p.result) && (p.note === undefined || typeof p.note === "string")
};

export function validateEvents(events) {
  if (!Array.isArray(events)) return false;
  const eventIds = new Set();
  const threadIds = new Set();
  const messageIds = new Set();
  const workIds = new Set();
  const deliverableIds = new Set();
  for (let i = 0; i < events.length; i++) {
    const event = events[i];
    if (!event || typeof event !== "object" || Array.isArray(event)) return false;
    if (typeof event.eventId !== "string" || !event.eventId.trim() || eventIds.has(event.eventId)) return false;
    if (event.sequence !== i + 1) return false;
    if (typeof event.occurredAt !== "string" || !Number.isFinite(Date.parse(event.occurredAt))) return false;
    if (!Object.hasOwn(EVENT_RULES, event.type)) return false;
    if (!event.payload || typeof event.payload !== "object" || Array.isArray(event.payload)) return false;
    if (!EVENT_RULES[event.type](event.payload)) return false;
    const p = event.payload;
    switch (event.type) {
      case "THREAD_CREATED":
        if (threadIds.has(p.threadId)) return false;
        threadIds.add(p.threadId);
        break;
      case "MESSAGE_ADDED":
        if (!threadIds.has(p.threadId) || messageIds.has(p.messageId)) return false;
        messageIds.add(p.messageId);
        break;
      case "WORK_CREATED":
        if (workIds.has(p.workId) || (p.threadId != null && !threadIds.has(p.threadId))) return false;
        workIds.add(p.workId);
        break;
      case "WORK_STATUS_CHANGED":
        if (!workIds.has(p.workId)) return false;
        break;
      case "DELIVERABLE_CREATED":
        if (deliverableIds.has(p.deliverableId) || (p.threadId != null && !threadIds.has(p.threadId))) return false;
        deliverableIds.add(p.deliverableId);
        break;
      case "ACCEPTANCE_RECORDED":
        if (!deliverableIds.has(p.deliverableId)) return false;
        break;
      default:
        return false;
    }
    eventIds.add(event.eventId);
  }
  return true;
}

// 起動時は保存内容を先に検査し、不正データをseedで上書きしない。
export function initializeStore(storage) {
  let raw;
  try {
    raw = storage.getItem(STORAGE_KEY);
  } catch (error) {
    return { store:null, raw:null, error, reason:"storage-read" };
  }

  if (raw !== null) {
    try {
      const parsed = JSON.parse(raw);
      if (!validateEvents(parsed)) throw new Error("Event Storeのイベント形式が不正です");
    } catch (error) {
      return { store:null, raw, error, reason:"invalid-data" };
    }
  }

  if (raw !== null) {
    return { store:createStore(storage), raw:null, error:null, reason:null };
  }

  // サンプルイベントは一時ストレージ上で全件生成し、完成したJSONを一度だけ保存する。
  // localStorageへの複数回追記でseedが途中まで残る状態を避ける。
  const seedValues = new Map();
  const seedStorage = {
    getItem: key => seedValues.get(key) ?? null,
    setItem: (key, value) => seedValues.set(key, value),
    removeItem: key => seedValues.delete(key)
  };
  const seedStoreInstance = createStore(seedStorage);
  try {
    seedStore(seedStoreInstance);
    const seededRaw = seedStorage.getItem(STORAGE_KEY);
    if (typeof seededRaw !== "string" || !seededRaw) throw new Error("サンプルデータを生成できませんでした");
    storage.setItem(STORAGE_KEY, seededRaw);
    if (storage.getItem(STORAGE_KEY) !== seededRaw) throw new Error("初期データの保存確認に失敗しました");
    return { store:createStore(storage), raw:null, error:null, reason:null };
  } catch (error) {
    let recoveryRaw = null;
    try {
      recoveryRaw = storage.getItem(STORAGE_KEY);
    } catch {
      // 読み取り不能時は復元可能なデータがあると案内しない。
    }
    return { store:null, raw:recoveryRaw, error, reason:"initialization" };
  }
}


export const BACKUP_STORAGE_KEY = "pokke.local.event-store.backup.v1";

// インポートはアプリ自身が出力した形式だけを受け付け、全履歴を検証してから置換する。
// 置換前のrawデータは別キーへ退避し、退避に失敗した場合は本体を書き換えない。
export function restoreEvents(storage, importRaw) {
  let parsed;
  try {
    parsed = JSON.parse(importRaw);
  } catch {
    throw new Error("JSONファイルを読み取れません");
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed) ||
      parsed.format !== "pokke-event-export-v1" || !Array.isArray(parsed.events) ||
      !validateEvents(parsed.events)) {
    throw new Error("Pokkeの形式ではないか、イベント履歴に不整合があります");
  }

  const currentRaw = storage.getItem(STORAGE_KEY);
  const replacementRaw = JSON.stringify(parsed.events);
  if (currentRaw !== null) storage.setItem(BACKUP_STORAGE_KEY, currentRaw);
  storage.setItem(STORAGE_KEY, replacementRaw);
  if (storage.getItem(STORAGE_KEY) !== replacementRaw) {
    throw new Error("復元後の保存確認に失敗しました。バックアップを保持しています");
  }
  return { eventCount: parsed.events.length, backupSaved: currentRaw !== null };
}
