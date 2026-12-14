import { createStore, seedStore, STORAGE_KEY } from "./store.js";

// 起動時は保存内容を先に検査し、不正データをseedで上書きしない。
export function initializeStore(storage) {
  let raw;
  try {
    raw = storage.getItem(STORAGE_KEY);
  } catch (error) {
    return { store:null, raw:null, error, reason:"storage-read" };
  }

  if (raw !== null && raw !== "") {
    try {
      const parsed = JSON.parse(raw);
      if (!Array.isArray(parsed)) throw new Error("Event Storeの形式が不正です");
    } catch (error) {
      return { store:null, raw, error, reason:"invalid-data" };
    }
  }

  const store = createStore(storage);
  try {
    seedStore(store);
    return { store, raw:null, error:null, reason:null };
  } catch (error) {
    // seed途中で失敗した場合も、現在の保存値を可能な限り退避対象として読む。
    let recoveryRaw = raw ?? null;
    try {
      recoveryRaw = storage.getItem(STORAGE_KEY);
    } catch {
      // 読み取り不能時は、取得済みraw以外を復元可能とは扱わない。
    }
    return { store:null, raw:recoveryRaw, error, reason:"initialization" };
  }
}
