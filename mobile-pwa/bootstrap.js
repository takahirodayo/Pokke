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
  for (let i = 0; i < events.length; i++) {
    const event = events[i];
    if (!event || typeof event !== "object" || Array.isArray(event)) return false;
    if (typeof event.eventId !== "string" || !event.eventId.trim() || eventIds.has(event.eventId)) return false;
    if (event.sequence !== i + 1) return false;
    if (typeof event.occurredAt !== "string" || !Number.isFinite(Date.parse(event.occurredAt))) return false;
    if (!Object.hasOwn(EVENT_RULES, event.type)) return false;
    if (!event.payload || typeof event.payload !== "object" || Array.isArray(event.payload)) return false;
    if (!EVENT_RULES[event.type](event.payload)) return false;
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

  const store = createStore(storage);
  try {
    seedStore(store);
    return { store, raw:null, error:null, reason:null };
  } catch (error) {
    let recoveryRaw = raw ?? null;
    try {
      recoveryRaw = storage.getItem(STORAGE_KEY);
    } catch {
      // 読み取り不能時は、取得済みraw以外を復元可能とは扱わない。
    }
    return { store:null, raw:recoveryRaw, error, reason:"initialization" };
  }
}
