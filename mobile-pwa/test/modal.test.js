import test from "node:test";
import assert from "node:assert/strict";
import { isModalSubmit } from "../modal.js";

test("明示的な保存ボタンだけをモーダル送信として扱う", () => {
  assert.equal(isModalSubmit({ dataset:{ modalSubmit:"true" } }), true);
  assert.equal(isModalSubmit({ dataset:{ modalCancel:"true" } }), false);
  assert.equal(isModalSubmit(null), false);
  assert.equal(isModalSubmit(undefined), false);
});
