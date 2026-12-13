# PWAテスト修正案・差分案（下書き・2026-12-13）

状態：ローカル下書き。コード変更・コミット・pushは行っていない。適用はユーザー明示承認が必要。
対象：feature/mobile-pwa-local-app（66f196d）の mobile-pwa/test/store.test.js

## 問題（確認済み）
現行テスト：
```js
test("crypto 自体が使えない環境でもIDが重複しない", () => {
  const ids = new Set(Array.from({ length: 1000 }, () => createId(undefined)));
  ...
});
```
実装は `export function createId(cryptoLike = globalThis.crypto)` であり、`createId(undefined)` はデフォルト引数が評価されてNodeの `globalThis.crypto` が使われる。したがって「crypto自体が使えない環境」の分岐（getRandomValuesも無い最終手段）は実際には通っておらず、テスト名の主張と実行経路が一致していない。一意性が確認できても、対象分岐を通った証明にはならない。

## 修正案（提案）
方針：実装は変更せず、テスト側で明示的に `null` を渡して対象分岐を通す。`createId(null)` は `cryptoLike?.randomUUID` / `cryptoLike?.getRandomValues` がいずれもundefinedとなり、最終手段分岐に入る。あわせて、分岐到達を一意性だけで主張しないため、globalThis.cryptoを差し替える既存テストと同様の到達確認を添える案も併記する。

差分案：
```diff
 test("crypto 自体が使えない環境でもIDが重複しない", () => {
-  const ids = new Set(Array.from({ length: 1000 }, () => createId(undefined)));
+  // undefined はデフォルト引数で globalThis.crypto に置き換わるため、
+  // crypto不在分岐を通すには明示的に null を渡す必要がある。
+  const ids = new Set(Array.from({ length: 1000 }, () => createId(null)));
   assert.equal(ids.size, 1000);
   for (const id of ids) assert.match(id, UUID_PATTERN);
 });
```

追加案（任意）：空オブジェクト注入で「randomUUIDもgetRandomValuesも無い」状態を明示するテストを分ける。
```js
test("randomUUIDもgetRandomValuesも無い環境でもUUID形式のIDを生成する", () => {
  assert.match(createId({}), UUID_PATTERN);
});
```

## 適用時の手順案（承認後）
1. feature/mobile-pwa-local-app で上記差分を適用する。
2. `npm test`（mobile-pwa）と `npm run check` を実行し、件数と結果を記録する。
3. コミットメッセージは `[みゅーちゃん][PWA修正] createIdのcrypto不在テストを明示null渡しに補正` 形式を候補とする。
4. push後、CI結果はみゅーちゃんが直接読めないため、チャッピー／たかひろ報告で確認する。実機再確認（起動・遷移・保存・再起動保持）とは分けて記録する。

## 注意
- 本修正はテストの主張と実行経路の一致を回復するもので、製品仕様変更ではない。
- 実装側の引数契約（null許容）を将来変える場合は、本テストも追随が必要。
- 適用・コミット・pushはいずれもユーザー明示承認が必要。本書は下書きであり実施許可ではない。
