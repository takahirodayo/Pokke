import { initializeStore, restoreEvents, BACKUP_STORAGE_KEY } from "./bootstrap.js";
import { seedStore, STORAGE_KEY } from "./store.js";
import { isModalSubmit } from "./modal.js";

let storage = null;
let startup;
try {
  storage = window.localStorage;
  startup = initializeStore(storage);
} catch (error) {
  startup = { store:null, raw:null, error, reason:"storage-access" };
}
const store = startup.store;
let recoveryRaw = startup.raw;
const app = document.querySelector("#app");
const modal = document.querySelector("#modal");
const modalTitle = document.querySelector("#modal-title");
const modalBody = document.querySelector("#modal-body");
const modalActions = document.querySelector("#modal-actions");
const toastNode = document.querySelector("#toast");
let currentView = "inbox";
let selectedThreadId = null;
let selectedDeliverableId = null;
let workFilter = "all";
let toastTimer;

const esc = value => String(value ?? "").replace(/[&<>"']/g, c => ({ "&":"&amp;", "<":"&lt;", ">":"&gt;", '"':"&quot;", "'":"&#39;" }[c]));
const shortDate = value => new Intl.DateTimeFormat("ja-JP", { month:"numeric", day:"numeric", hour:"2-digit", minute:"2-digit" }).format(new Date(value));
const statusLabel = value => ({ todo:"未着手", doing:"進行中", interrupted:"中断中", done:"完了", cancelled:"中止" }[value] ?? value);
const acceptanceLabel = value => ({ pending:"確認待ち", accepted:"受入済み", rejected:"差し戻し", blocked:"保留" }[value] ?? value);

function toast(message, persistent = false) {
  toastNode.textContent = message;
  toastNode.classList.add("show");
  clearTimeout(toastTimer);
  if (!persistent) toastTimer = setTimeout(() => toastNode.classList.remove("show"), 2200);
}

function showStorageFailure(error) {
  if (modal.open) modal.close();
  toast("保存状態を確認できません。二重登録を避けるため同じ操作を繰り返さず、再読み込みして記録を確認してください。", true);
}

function exportRecoveryRaw() {
  if (recoveryRaw === null || recoveryRaw === undefined) return;
  const blob = new Blob([recoveryRaw], { type:"application/json" });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = "pokke-recovery-raw.json";
  a.click();
  URL.revokeObjectURL(url);
}

function renderInitializationError() {
  const reason = startup.reason;
  const message = reason === "invalid-data"
    ? "保存データのJSON形式を読み取れませんでした。元データは変更していません。"
    : reason === "storage-read" || reason === "storage-access"
      ? "このブラウザのローカル保存領域を読み取れません。ブラウザ設定やプライベートモードを確認してください。"
      : "初期化中に保存エラーが発生しました。既存データを自動削除・初期化していません。";
  app.innerHTML = '<div class="empty-state"><div class="empty-icon">!</div><h2>保存データを開けません</h2><p>' + esc(message) + '</p><p class="subcopy">データ保護のため、サンプルデータへの自動リセットは行いません。</p>' +
    (recoveryRaw !== null && recoveryRaw !== undefined ? '<button class="secondary-button" data-action="export-recovery">読み取れた元データを書き出す</button>' : '') +
    (storage ? '<button class="primary-button" data-action="import">検証済みJSONから復元</button>' : '') +
    '</div>';
}

function openModal(title, fields, onSubmit, submitLabel = "保存する") {
  modalTitle.textContent = title;
  modalBody.innerHTML = fields;
  modalActions.innerHTML = '<button class="quiet-button" type="button" data-modal-cancel>キャンセル</button><button class="primary-button" type="submit" data-modal-submit="true">' + esc(submitLabel) + '</button>';
  modal.showModal();
  modalBody.querySelector("input,textarea,select")?.focus();
  modal.onsubmit = event => {
    event.preventDefault();
    if (!isModalSubmit(event.submitter)) return;
    try {
      const values = Object.fromEntries([...modalBody.querySelectorAll("[name]")].map(el => [el.name, el.value]));
      if (onSubmit(values) !== false) modal.close();
    } catch (error) {
      showStorageFailure(error);
    }
  };
}

function emptyState(icon, title, text, action = "") {
  return '<div class="empty-state"><div class="empty-icon">' + icon + '</div><h3>' + esc(title) + '</h3><p>' + esc(text) + '</p>' + action + '</div>';
}

function render() {
  if (!store) { renderInitializationError(); return; }
  try {
    const state = store.getState();
    document.querySelectorAll(".nav-item").forEach(node => node.classList.toggle("active", node.dataset.view === currentView));
    const pending = state.deliverables.filter(x => x.acceptance === "pending").length;
    document.querySelector("#inbox-count").textContent = pending ? String(pending) : "";
    if (selectedThreadId && currentView === "threads") {
      app.innerHTML = renderThreadDetail(state, selectedThreadId);
      return;
    }
    selectedThreadId = null;
    if (currentView === "inbox") app.innerHTML = renderInbox(state);
    if (currentView === "threads") app.innerHTML = renderThreads(state);
    if (currentView === "work") app.innerHTML = renderWork(state);
    if (currentView === "docs") {
      app.innerHTML = renderDocs(state);
      if (selectedDeliverableId) {
        const target = app.querySelector('[data-doc-id="' + CSS.escape(selectedDeliverableId) + '"]');
        if (target) { target.scrollIntoView({ block:"center", behavior:"smooth" }); target.classList.add("focused-doc"); }
      }
    }
    if (currentView === "settings") app.innerHTML = renderSettings();
  } catch (error) {
    showStorageFailure(error);
  }
}

function threadRow(thread) {
  const last = thread.messages.at(-1);
  return '<div class="list-row" data-action="open-thread" data-id="' + esc(thread.id) + '" role="button" tabindex="0">' +
    '<div class="thread-avatar">' + esc((thread.title || "P").slice(0,1)) + '</div>' +
    '<div class="row-content"><div class="row-title">' + esc(thread.title) + '</div><div class="row-preview">' + esc(last ? last.sender + "： " + last.body : thread.topic || "メッセージはまだありません") + '</div></div>' +
    '<div class="row-trailing"><span class="row-time">' + shortDate(last?.occurredAt ?? thread.createdAt) + '</span><span class="pill purple">' + thread.messages.length + '件</span></div></div>';
}

function workCard(work) {
  const statuses = ["todo","doing","interrupted","done","cancelled"];
  const next = statuses[(statuses.indexOf(work.status) + 1) % statuses.length];
  const pill = work.status === "done" ? "green" : work.status === "interrupted" ? "amber" : "purple";
  return '<article class="surface-card work-card"><button class="work-check ' + (work.status === "done" ? "done" : "") + '" data-action="cycle-work" data-id="' + esc(work.id) + '" data-next="' + next + '" aria-label="作業状態を変更">' + (work.status === "done" ? "✓" : "") + '</button><div class="card-main"><div class="work-title">' + esc(work.title) + '</div><div class="work-meta">' + esc(work.assignee) + ' · <span class="pill ' + pill + '">' + statusLabel(work.status) + '</span></div></div><button class="icon-button" data-action="work-menu" data-id="' + esc(work.id) + '" data-next="' + next + '" aria-label="状態を変更">···</button></article>';
}

function renderInbox(state) {
  const pending = state.deliverables.filter(x => x.acceptance === "pending");
  const activeWorks = state.works.filter(x => !["done","cancelled"].includes(x.status));
  const approvals = pending.length ? pending.map(item =>
    '<article class="surface-card approval-card"><span class="priority-bar"></span><div class="card-main"><div class="meta-line"><span class="pill amber">確認待ち</span><span>' + esc(item.owner) + '</span></div><div class="card-title">' + esc(item.title) + '</div><div class="card-desc">' + esc(item.description || "受入条件と内容を確認してください。") + '</div><div class="card-footer"><span class="subcopy">' + shortDate(item.createdAt) + '</span><button class="secondary-button small-button" data-action="open-doc" data-id="' + esc(item.id) + '">確認する</button></div></div></article>'
  ).join("") : emptyState("✓","確認待ちはありません","新しい資料が登録されると、ここに表示されます。");
  const activity = state.activities.slice(0,5).map(item =>
    '<div class="activity-item"><span class="activity-dot"></span><span class="activity-text">' + esc(item.text) + '</span><span class="activity-time">' + shortDate(item.at) + '</span></div>'
  ).join("");
  const recentThreads = state.threads.slice(0,3).map(threadRow).join("");
  return '<div class="page-head"><div><div class="eyebrow">Your workspace</div><h1>おかえりなさい</h1><p class="subcopy">あなたの確認が必要なものから。</p></div><button class="primary-button" data-action="new-thread">＋ 新しい依頼</button></div>' +
    '<section class="hero-card"><div><div class="eyebrow">あなたの確認待ち</div><div class="hero-number">' + pending.length + ' 件</div><div class="hero-note">資料の受入判断が必要です</div></div><div class="hero-arrow">›</div></section>' +
    '<div class="section-head"><h2>優先して確認</h2><span class="subcopy">' + pending.length + ' items</span></div><div class="card-list">' + approvals + '</div>' +
    '<div class="section-head"><h2>進行中の作業</h2><button class="quiet-button small-button" data-action="navigate" data-view="work">すべて見る</button></div><div class="card-list">' +
    (activeWorks.slice(0,2).map(workCard).join("") || emptyState("◷","作業はありません","新しい作業を追加できます。")) + '</div>' +
    '<div class="section-head"><h2>最近のスレッド</h2><button class="quiet-button small-button" data-action="navigate" data-view="threads">一覧へ</button></div><div class="surface-card">' +
    (recentThreads || '<p class="subcopy">まだスレッドはありません。</p>') + '</div>' +
    '<div class="section-head"><h2>最近の動き</h2><span class="subcopy">端末内の記録</span></div><div class="activity-list">' +
    (activity || '<p class="subcopy">記録はまだありません。</p>') + '</div>';
}

function renderThreads(state) {
  return '<div class="page-head"><div><div class="eyebrow">Workspace</div><h1>スレッド</h1><p class="subcopy">テーマごとの会話と判断履歴。</p></div><button class="primary-button" data-action="new-thread">＋ 作成</button></div>' +
    '<div class="surface-card">' + (state.threads.map(threadRow).join("") || emptyState("▤","スレッドがありません","最初の依頼を作成しましょう。")) + '</div>' +
    '<p class="manual-note" style="margin-top:14px">この試作版ではAIへの送信は行いません。AIメンバーの発言は、手動で記録した内容として保存できます。</p>';
}

function renderThreadDetail(state, id) {
  const thread = state.threads.find(x => x.id === id);
  if (!thread) { selectedThreadId = null; return renderThreads(state); }
  const messages = thread.messages.map(message =>
    '<div class="message ' + (message.sender === "自分" ? "mine" : "") + '"><div class="message-author">' + esc(message.sender) + '</div><div class="message-body">' + esc(message.body) + '</div><div class="message-time">' + shortDate(message.occurredAt) + '</div></div>'
  ).join("");
  const related = state.works.filter(x => x.threadId === thread.id).map(workCard).join("");
  return '<div class="thread-top"><button class="back-button" data-action="thread-back" aria-label="戻る">‹</button><div><div class="thread-title">' + esc(thread.title) + '</div><div class="meta-line">' + esc(thread.topic || "スレッド") + ' · ' + thread.messages.length + '件</div></div></div>' +
    '<div class="manual-note">AI接続は未実装です。ここで記録したメッセージは端末内に保存されるだけで、外部には送信されません。</div>' +
    '<div class="thread-messages">' + (messages || emptyState("✎","最初のメッセージを記録","下の入力欄から会話を追加できます。")) + '</div>' +
    '<form class="composer" id="message-form"><select name="sender" aria-label="記録する発言者"><option>自分</option><option>みゅーちゃん（手動記録）</option><option>チャッピー（手動記録）</option><option>クロちゃん（手動記録）</option></select><textarea name="body" placeholder="メッセージを記録…" required maxlength="5000" aria-label="メッセージ"></textarea><button type="submit" aria-label="記録する">↑</button></form>' +
    '<div class="section-head"><h2>関連する作業</h2><button class="quiet-button small-button" data-action="new-work" data-thread-id="' + esc(thread.id) + '">＋ 作業を追加</button></div>' +
    '<div class="card-list">' + (related || '<p class="subcopy">関連する作業はありません。</p>') + '</div>';
}

function renderWork(state) {
  const counts = { todo:0, doing:0, interrupted:0, done:0, cancelled:0 };
  state.works.forEach(x => { if (counts[x.status] !== undefined) counts[x.status]++; });
  const filters = [["all","すべて",state.works.length],["todo","未着手",counts.todo],["doing","進行中",counts.doing],["interrupted","中断中",counts.interrupted],["done","完了",counts.done],["cancelled","中止",counts.cancelled]];
  const chips = filters.map(([key,label,count]) => '<button type="button" class="filter-chip ' + (workFilter === key ? "active" : "") + '" data-action="filter-work" data-filter="' + key + '" aria-pressed="' + (workFilter === key) + '">' + label + " " + count + '</button>').join("");
  const visible = workFilter === "all" ? state.works : state.works.filter(x => x.status === workFilter);
  return '<div class="page-head"><div><div class="eyebrow">Work tracker</div><h1>作業</h1><p class="subcopy">担当と状態を端末内で管理します。</p></div><button class="primary-button" data-action="new-work">＋ 追加</button></div>' +
    '<div class="filter-row" role="group" aria-label="作業状態で絞り込む">' + chips + '</div>' +
    '<div class="card-list">' + (visible.map(workCard).join("") || emptyState("◷","該当する作業はありません","別の状態を選ぶか、新しい作業を追加してください。")) + '</div>';
}

function renderDocs(state) {
  const docs = state.deliverables.map(item => {
    const tone = item.acceptance === "accepted" ? "green" : item.acceptance === "rejected" ? "red" : item.acceptance === "blocked" ? "amber" : "purple";
    const actions = item.acceptance === "pending"
      ? '<div class="doc-actions"><button class="secondary-button small-button" data-action="accept-doc" data-id="' + esc(item.id) + '">受け入れる</button><button class="quiet-button small-button" data-action="block-doc" data-id="' + esc(item.id) + '">保留</button><button class="danger-button small-button" data-action="reject-doc" data-id="' + esc(item.id) + '">差し戻す</button></div>'
      : '<div class="doc-actions"><button class="quiet-button small-button" data-action="reopen-doc" data-id="' + esc(item.id) + '">判断をやり直す</button></div>';
    return '<article class="surface-card doc-card" data-doc-id="' + esc(item.id) + '"><div class="doc-icon">▤</div><div class="doc-content"><div class="meta-line"><span class="pill ' + tone + '">' + acceptanceLabel(item.acceptance) + '</span><span>' + esc(item.owner) + '</span></div><div class="card-title">' + esc(item.title) + '</div><div class="card-desc">' + esc(item.description) + '</div><div class="card-desc" style="margin-top:7px">登録：' + shortDate(item.createdAt) + '</div>' + actions +
      (item.acceptanceNote ? '<p class="subcopy" style="margin-top:8px">メモ：' + esc(item.acceptanceNote) + '</p>' : '') + '</div></article>';
  }).join("");
  return '<div class="page-head"><div><div class="eyebrow">Deliverables</div><h1>資料</h1><p class="subcopy">成果物と受入判断を管理します。</p></div><button class="primary-button" data-action="new-doc">＋ 登録</button></div>' +
    '<div class="card-list">' + (docs || emptyState("▧","資料はありません","成果物を登録して、受入状態を記録できます。")) + '</div>';
}

function renderSettings() {
  const count = store.readEvents().length;
  const hasBackup = storage.getItem(BACKUP_STORAGE_KEY) !== null;
  return '<div class="page-head"><div><div class="eyebrow">Preferences</div><h1>設定</h1><p class="subcopy">この試作版の保存・データ管理。</p></div></div>' +
    '<div class="notice-box">Pokke モバイル試作版<br>AI Runtime・外部送信・クラウド同期は未接続です。すべての操作はこのブラウザ内で完結します。</div>' +
    '<div class="section-head"><h2>保存データ</h2></div><div class="surface-card settings-card"><div class="setting-row"><span>保存先</span><span class="setting-value">この端末のブラウザ</span></div><div class="setting-row"><span>イベント記録</span><span class="setting-value">' + count + '件</span></div><div class="setting-row"><span>同期</span><span class="setting-value">未接続（ローカルのみ）</span></div></div>' +
    '<div class="section-head"><h2>データ操作</h2></div><div class="surface-card settings-card"><div class="setting-row"><span>イベント履歴をエクスポート</span><button class="secondary-button small-button" data-action="export">JSON保存</button></div><div class="setting-row"><span>JSONバックアップから復元</span><button class="secondary-button small-button" data-action="import">読み込む</button></div>' +
    (hasBackup ? '<div class="setting-row"><span>置換前バックアップ</span><button class="quiet-button small-button" data-action="export-backup">保存</button></div>' : '') +
    '<div class="setting-row"><span>サンプル状態に戻す</span><button class="danger-button small-button" data-action="reset">リセット</button></div></div>' +
    '<div class="surface-card danger-zone" style="padding:14px"><div class="card-title">データについて</div><p class="card-desc">ブラウザのデータ削除・別端末への移行では、保存内容が失われる場合があります。定期的にJSONをエクスポートしてください。エクスポートにはスレッド本文が含まれます。</p></div><p class="subcopy" style="text-align:center;margin-top:22px">Pokke · Local prototype 0.1</p>';
}

function syncRoute(replace = false) {
  const params = new URLSearchParams();
  params.set("view", currentView);
  if (currentView === "threads" && selectedThreadId) params.set("thread", selectedThreadId);
  if (currentView === "docs" && selectedDeliverableId) params.set("doc", selectedDeliverableId);
  const hash = "#" + params.toString();
  if (location.hash !== hash) (replace ? history.replaceState : history.pushState).call(history, null, "", hash);
}

function restoreRoute() {
  const params = new URLSearchParams(location.hash.replace(/^#/, ""));
  const allowed = ["inbox","threads","work","docs","settings"];
  const view = params.get("view");
  currentView = allowed.includes(view) ? view : "inbox";
  selectedThreadId = currentView === "threads" ? params.get("thread") : null;
  selectedDeliverableId = currentView === "docs" ? params.get("doc") : null;
  render();
}

function showView(view) {
  currentView = view;
  selectedThreadId = null;
  selectedDeliverableId = null;
  syncRoute();
  render();
  window.scrollTo({ top:0, behavior:"smooth" });
}

function field(label, name, placeholder, required = true) {
  return '<div class="form-field"><label for="field-' + name + '">' + esc(label) + '</label><input id="field-' + name + '" name="' + name + '" type="text" placeholder="' + esc(placeholder) + '" ' + (required ? "required" : "") + ' maxlength="160"></div>';
}

function openNewThread() {
  openModal("新しいスレッド", field("タイトル","title","例：Pokke MVPの画面構成") + field("テーマ・補足","topic","任意のメモ",false), values => {
    if (!values.title?.trim()) return false;
    const event = store.createThread(values.title.trim(), values.topic?.trim() ?? "");
    selectedThreadId = event.payload.threadId;
    currentView = "threads";
    syncRoute();
    render();
    toast("スレッドを作成しました");
  }, "作成する");
}

function openNewWork(threadId = null) {
  const options = store.getState().threads.map(x => '<option value="' + esc(x.id) + '" ' + (x.id === threadId ? "selected" : "") + '>' + esc(x.title) + '</option>').join("");
  const fields = field("作業内容","title","例：画面遷移を確認する") +
    '<div class="form-field"><label for="field-assignee">担当</label><select id="field-assignee" name="assignee"><option>自分</option><option>みゅーちゃん（手動記録）</option><option>チャッピー（手動記録）</option><option>クロちゃん（手動記録）</option></select></div>' +
    '<div class="form-field"><label for="field-thread">関連スレッド</label><select id="field-thread" name="threadId"><option value="">なし</option>' + options + '</select></div>';
  openModal("作業を追加", fields, values => {
    if (!values.title?.trim()) return false;
    store.createWork(values.title.trim(), values.assignee, values.threadId || null);
    render(); toast("作業を追加しました");
  }, "追加する");
}

function openNewDoc() {
  const fields = field("資料名","title","例：画面構成案 v0.1") +
    '<div class="form-field"><label for="field-description">説明</label><textarea id="field-description" name="description" placeholder="内容・確認ポイント"></textarea></div>' +
    field("作成者・提出者","owner","例：自分");
  openModal("資料を登録", fields, values => {
    if (!values.title?.trim() || !values.owner?.trim()) return false;
    store.createDeliverable(values.title.trim(), values.description.trim(), values.owner.trim());
    render(); toast("資料を登録しました");
  }, "登録する");
}

function recordAcceptance(id, result) {
  const item = store.getState().deliverables.find(x => x.id === id);
  if (!item) return;
  const label = result === "accepted" ? "資料を受け入れる" : result === "rejected" ? "差し戻す" : result === "blocked" ? "保留にする" : "判断をやり直す";
  openModal(label, '<p class="subcopy" style="margin:0 0 12px">' + esc(item.title) + '</p><div class="form-field"><label for="field-note">判断メモ（任意）</label><textarea id="field-note" name="note" placeholder="判断理由・修正してほしい点"></textarea></div>', values => {
    store.recordAcceptance(id, result, values.note?.trim() ?? "");
    render(); toast("受入判断を記録しました");
  }, "記録する");
}

function downloadJson(raw, filename) {
  const blob = new Blob([raw], { type:"application/json" });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a"); a.href = url; a.download = filename; a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function exportEvents() {
  const raw = JSON.stringify({ format:"pokke-event-export-v1", exportedAt:new Date().toISOString(), events:store.readEvents() }, null, 2);
  downloadJson(raw, "pokke-local-data.json");
  toast("JSONを書き出しました");
}

function exportBackupRaw() {
  const raw = storage.getItem(BACKUP_STORAGE_KEY);
  if (raw === null) { toast("バックアップはありません"); return; }
  downloadJson(raw, "pokke-before-restore-backup.json");
  toast("置換前バックアップを書き出しました");
}

function chooseImportFile() {
  if (!storage) { toast("このブラウザの保存領域を利用できません", true); return; }
  const input = document.createElement("input");
  input.type = "file";
  input.accept = "application/json,.json";
  input.addEventListener("change", async () => {
    const file = input.files?.[0];
    if (!file) return;
    try {
      const result = restoreEvents(storage, await file.text());
      toast(result.backupSaved
        ? result.eventCount + "件を復元しました。置換前データはバックアップ済みです。"
        : result.eventCount + "件を復元しました。");
      window.location.reload();
    } catch (error) {
      toast("復元できませんでした: " + error.message, true);
    }
  }, { once:true });
  input.click();
}

document.querySelector(".bottom-nav").addEventListener("click", event => {
  const button = event.target.closest("[data-view]");
  if (button) showView(button.dataset.view);
});
document.querySelector("#profile-button").addEventListener("click", () => showView("settings"));

app.addEventListener("click", event => {
  const target = event.target.closest("[data-action]");
  if (!target) return;
  if (target.dataset.action === "export-recovery") {
    try { exportRecoveryRaw(); } catch (error) { showStorageFailure(error); }
    return;
  }
  if (target.dataset.action === "import") { chooseImportFile(); return; }
  if (target.dataset.action === "export-backup") {
    try { exportBackupRaw(); } catch (error) { toast("バックアップを書き出せませんでした", true); }
    return;
  }
  if (!store) return;
  const { action, id } = target.dataset;
  try {
  if (action === "navigate") showView(target.dataset.view);
  if (action === "new-thread") openNewThread();
  if (action === "new-work") openNewWork(target.dataset.threadId || null);
  if (action === "new-doc") openNewDoc();
  if (action === "open-thread") { selectedThreadId = id; currentView = "threads"; syncRoute(); render(); }
  if (action === "thread-back") { selectedThreadId = null; syncRoute(); render(); }
  if (action === "filter-work") { workFilter = target.dataset.filter || "all"; render(); }
  if (action === "cycle-work" || action === "work-menu") {
    const work = store.getState().works.find(x => x.id === id);
    if (!work) return;
    const next = action === "work-menu" ? target.dataset.next : target.dataset.next;
    store.changeWorkStatus(id, next); render(); toast("作業状態を更新しました");
  }
  if (action === "open-doc") { selectedDeliverableId = id; currentView = "docs"; syncRoute(); render(); }
  if (action === "accept-doc") recordAcceptance(id, "accepted");
  if (action === "reject-doc") recordAcceptance(id, "rejected");
  if (action === "block-doc") recordAcceptance(id, "blocked");
  if (action === "reopen-doc") recordAcceptance(id, "pending");
  if (action === "export") exportEvents();
  if (action === "reset") {
    openModal("サンプル状態に戻す", '<p class="subcopy">現在の端末内データを削除し、初期サンプルに戻します。この操作は元に戻せません。</p>', () => {
      const currentRaw = storage.getItem(STORAGE_KEY);
      if (currentRaw !== null) storage.setItem(BACKUP_STORAGE_KEY, currentRaw);
      storage.removeItem(STORAGE_KEY);
      seedStore(store); showView("inbox"); toast("サンプル状態に戻しました。直前のデータはバックアップに保存しました");
    }, "リセットする");
  }
  if (action === "modal-cancel") modal.close();
  } catch (error) {
    showStorageFailure(error);
  }
});

app.addEventListener("submit", event => {
  if (event.target.id !== "message-form") return;
  event.preventDefault();
  const formData = new FormData(event.target);
  const body = formData.get("body")?.toString().trim();
  const sender = formData.get("sender")?.toString() || "自分";
  if (!body || !selectedThreadId) return;
  try {
    store.addMessage(selectedThreadId, sender, body);
    syncRoute(true);
    render(); toast("メッセージを端末内に記録しました");
  } catch (error) {
    showStorageFailure(error);
  }
});
modal.addEventListener("click", event => { if (event.target.closest("[data-modal-cancel]") || event.target === modal) modal.close(); });
modal.addEventListener("close", () => { modal.onsubmit = null; });
restoreRoute();
window.addEventListener("popstate", restoreRoute);
if (store && "serviceWorker" in navigator && location.protocol.startsWith("http")) {
  window.addEventListener("load", () => navigator.serviceWorker.register("./sw.js").catch(() => {}));
}
