export const STORAGE_KEY = "pokke.local.event-store.v1";

const allowedTypes = new Set([
  "THREAD_CREATED", "MESSAGE_ADDED", "WORK_CREATED", "WORK_STATUS_CHANGED",
  "DELIVERABLE_CREATED", "ACCEPTANCE_RECORDED"
]);

export function projectEvents(events) {
  const state = { threads: [], works: [], deliverables: [], activities: [] };
  const threads = new Map();
  const works = new Map();
  const deliverables = new Map();

  for (const event of [...events].sort((a, b) => a.sequence - b.sequence)) {
    const p = event.payload ?? {};
    switch (event.type) {
      case "THREAD_CREATED": {
        const item = { id: p.threadId, title: p.title, topic: p.topic ?? "", createdAt: event.occurredAt, messages: [] };
        threads.set(item.id, item);
        state.activities.push({ id: event.eventId, text: "スレッド「" + item.title + "」を作成", at: event.occurredAt });
        break;
      }
      case "MESSAGE_ADDED": {
        const thread = threads.get(p.threadId);
        if (thread) {
          thread.messages.push({ id: p.messageId, sender: p.sender, body: p.body, occurredAt: event.occurredAt });
          state.activities.push({ id: event.eventId, text: p.sender + "が「" + thread.title + "」にメッセージを記録", at: event.occurredAt });
        }
        break;
      }
      case "WORK_CREATED": {
        const item = { id: p.workId, title: p.title, assignee: p.assignee, threadId: p.threadId ?? null, status: "todo", createdAt: event.occurredAt };
        works.set(item.id, item);
        state.activities.push({ id: event.eventId, text: "作業「" + item.title + "」を追加", at: event.occurredAt });
        break;
      }
      case "WORK_STATUS_CHANGED": {
        const item = works.get(p.workId);
        if (item) {
          item.status = p.status;
          const labels = { todo:"未着手", doing:"進行中", interrupted:"中断中", done:"完了", cancelled:"中止" };
          state.activities.push({ id: event.eventId, text: "作業「" + item.title + "」を「" + (labels[p.status] ?? "状態変更") + "」に変更", at: event.occurredAt });
        }
        break;
      }
      case "DELIVERABLE_CREATED": {
        const item = { id: p.deliverableId, title: p.title, description: p.description ?? "", owner: p.owner, threadId: p.threadId ?? null, acceptance: "pending", createdAt: event.occurredAt };
        deliverables.set(item.id, item);
        state.activities.push({ id: event.eventId, text: "資料「" + item.title + "」を登録", at: event.occurredAt });
        break;
      }
      case "ACCEPTANCE_RECORDED": {
        const item = deliverables.get(p.deliverableId);
        if (item) {
          item.acceptance = p.result;
          item.acceptanceNote = p.note ?? "";
          item.acceptedAt = event.occurredAt;
          const labels = { pending:"確認待ち", accepted:"受入済み", rejected:"差し戻し", blocked:"保留" };
          state.activities.push({ id: event.eventId, text: "資料「" + item.title + "」を「" + (labels[p.result] ?? "判断更新") + "」に変更", at: event.occurredAt });
        }
        break;
      }
      default: break;
    }
  }

  for (const thread of threads.values()) {
    thread.lastActivityAt = thread.messages.at(-1)?.occurredAt ?? thread.createdAt;
  }
  state.threads = [...threads.values()].sort((a, b) => {
    const byActivity = b.lastActivityAt.localeCompare(a.lastActivityAt);
    return byActivity || b.id.localeCompare(a.id);
  });
  state.works = [...works.values()].sort((a, b) => b.createdAt.localeCompare(a.createdAt));
  state.deliverables = [...deliverables.values()].sort((a, b) => b.createdAt.localeCompare(a.createdAt));
  state.activities = state.activities.slice(-30).reverse();
  return state;
}

// ID生成は通常 crypto.randomUUID() を使うが、LAN内HTTPのような
// 非セキュアコンテキストでは randomUUID が存在せず、初期データ登録
// （seedStore）で例外となり画面が「準備しています…」のまま止まる。
// そのため、利用できない環境でも同じUUID形式の文字列を返せる
// フォールバックを用意し、既存イベントのID形式との互換性を保つ。
let fallbackCounter = 0;

export function createId(cryptoLike = globalThis.crypto) {
  if (typeof cryptoLike?.randomUUID === "function") {
    return cryptoLike.randomUUID();
  }
  const bytes = new Uint8Array(16);
  if (typeof cryptoLike?.getRandomValues === "function") {
    cryptoLike.getRandomValues(bytes);
  } else {
    // getRandomValues も使えない環境向けの最終手段。
    // 時刻と単調増加カウンタを混ぜ、同一セッション内での重複を避ける。
    fallbackCounter = (fallbackCounter + 1) >>> 0;
    const seed = Date.now() ^ (fallbackCounter * 0x9e3779b9);
    for (let i = 0; i < bytes.length; i++) {
      bytes[i] = Math.floor(Math.random() * 256) ^ ((seed >>> ((i % 4) * 8)) & 0xff);
    }
    bytes[12] = (fallbackCounter >>> 24) & 0xff;
    bytes[13] = (fallbackCounter >>> 16) & 0xff;
    bytes[14] = (fallbackCounter >>> 8) & 0xff;
    bytes[15] = fallbackCounter & 0xff;
  }
  // UUID version 4 / variant ビットを設定し、randomUUID と同じ形式にする。
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = [...bytes].map(b => b.toString(16).padStart(2, "0")).join("");
  return hex.slice(0, 8) + "-" + hex.slice(8, 12) + "-" + hex.slice(12, 16) + "-" + hex.slice(16, 20) + "-" + hex.slice(20);
}

export function createStore(storage, options = {}) {
  const now = options.now ?? (() => new Date().toISOString());
  const idFactory = options.idFactory ?? (() => createId());

  function readEvents() {
    const raw = storage.getItem(STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) throw new Error("Event Storeの形式が不正です");
    return parsed;
  }

  function append(type, payload) {
    if (!allowedTypes.has(type)) throw new Error("未対応のイベントです: " + type);
    const events = readEvents();
    const event = { eventId: idFactory(), sequence: events.length + 1, type, occurredAt: now(), payload: structuredClone(payload) };
    events.push(event);
    storage.setItem(STORAGE_KEY, JSON.stringify(events));
    const verified = readEvents();
    if (verified.length !== event.sequence || verified.at(-1)?.eventId !== event.eventId) {
      throw new Error("Event Storeへの保存確認に失敗しました");
    }
    return event;
  }

  return {
    readEvents,
    getState: () => projectEvents(readEvents()),
    append,
    createThread: (title, topic = "") => append("THREAD_CREATED", { threadId: idFactory(), title, topic }),
    addMessage: (threadId, sender, body) => append("MESSAGE_ADDED", { threadId, messageId: idFactory(), sender, body }),
    createWork: (title, assignee, threadId = null) => append("WORK_CREATED", { workId: idFactory(), title, assignee, threadId }),
    changeWorkStatus: (workId, status) => append("WORK_STATUS_CHANGED", { workId, status }),
    createDeliverable: (title, description, owner, threadId = null) => append("DELIVERABLE_CREATED", { deliverableId: idFactory(), title, description, owner, threadId }),
    recordAcceptance: (deliverableId, result, note = "") => append("ACCEPTANCE_RECORDED", { deliverableId, result, note })
  };
}

export function seedStore(store) {
  if (store.readEvents().length > 0) return;
  const t1 = store.createThread("Pokke MVPの画面構成", "スマホUI / MVP");
  const t2 = store.createThread("CLI接続方式の整理", "AI接続 / 保留中");
  const t3 = store.createThread("ローカル保存とイベント履歴", "データ設計");
  const ids = [t1.payload.threadId, t2.payload.threadId, t3.payload.threadId];
  store.addMessage(ids[0], "みゅーちゃん（手動記録）", "受信箱を起点に、スレッド・作業・資料へ移動できる構成を提案します。");
  store.addMessage(ids[0], "自分", "まずはAI接続なしで、画面とローカル操作を確認したい。");
  store.addMessage(ids[1], "チャッピー（手動記録）", "CLIの起動・認証・送信処理は未接続です。候補比較と安全条件の整理までに留めます。");
  store.createWork("受信箱・スレッド画面を確認する", "自分", ids[0]);
  store.createWork("ローカルデータの保存と復元を確認する", "自分", ids[2]);
  store.createWork("AI接続方式を別途レビューする", "チャッピー（手動記録）", ids[1]);
  const d1 = store.createDeliverable("スマホUI プロトタイプ", "受信箱・スレッド・作業・資料の画面と操作", "Pokke");
  store.createDeliverable("CLI接続方式の比較メモ", "実接続はまだ行わない。", "Pokke");
  store.recordAcceptance(d1.payload.deliverableId, "pending");
}
