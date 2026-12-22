package dayo.pokke.spike

import android.app.Activity
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Debug
import android.view.ViewGroup
import android.widget.*
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import kotlinx.coroutines.*
import java.io.File
import java.security.MessageDigest

// Pokke Android縦切りSpike（2026-12-22）
// 目的: 入力→生成→批判チェック→承認→kill後も履歴が壊れない、を実機で1本通す。
// Spike限定の簡略構成。本番EventStore・Design Fixには波及させない。
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var output: TextView
    private lateinit var history: TextView
    private lateinit var db: SQLiteDatabase
    private var engine: Engine? = null
    private var lastDraftBlob: String? = null
    private var runJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    companion object {
        const val EXPECTED_SHA = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
        const val REQ_PICK = 1
    }

    private val modelFile get() = File(filesDir, "model.litertlm")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        db = SQLiteDatabase.openOrCreateDatabase(File(filesDir, "spike.db"), null)
        db.execSQL("PRAGMA journal_mode=WAL")
        db.execSQL("CREATE TABLE IF NOT EXISTS events(seq INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, payload TEXT, sha256 TEXT, created_at INTEGER)")

        val root = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        root.addView(col)
        fun tv(t: String) = TextView(this).apply { text = t; textSize = 15f }.also { col.addView(it) }
        fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }.also { col.addView(it) }

        tv("Pokke Spike：下書きも批判チェックも同じモデル（Gemma 4 E2B）の役割切替です。独立した複数AIではありません。")
        status = tv("")
        btn("1. モデルファイルを選んで取込（SHA-256照合）") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
            }, REQ_PICK)
        }
        input = EditText(this).apply { hint = "お題を入力（例: 週末のゴルフ練習計画を考えて）"; minLines = 2 }
        col.addView(input)
        btn("2. 実行（下書き→批判チェック）") { run() }
        btn("キャンセル") { runJob?.cancel(); log("キャンセル要求（推論中は即時停止しない場合があります）") }
        output = tv("")
        btn("3. 承認する") { approve() }
        tv("履歴:")
        history = tv("")
        setContentView(root)
        refresh()
    }

    private fun log(msg: String) { status.text = msg; appendEvent("log", msg) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun appendEvent(type: String, payload: String) {
        db.execSQL("INSERT INTO events(type,payload,sha256,created_at) VALUES(?,?,?,?)",
            arrayOf<Any>(type, payload, sha256(payload.toByteArray()), System.currentTimeMillis()))
    }

    private fun metrics(tag: String): String {
        val pssMb = Debug.getPss() / 1024
        val batt = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        return "$tag PSS=${pssMb}MB 電池温度=${temp / 10.0}℃"
    }

    private fun refresh() {
        val sb = StringBuilder()
        db.rawQuery("SELECT seq,type,payload FROM events ORDER BY seq", null).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(2)
                sb.append("#${c.getLong(0)} ${c.getString(1)}: ${p.take(120)}\n")
            }
        }
        // 未完了run検出: 最後のrun_started以降にapprovedが無ければIncomplete表示。自動再実行はしない。
        var incomplete = false
        db.rawQuery("SELECT type,payload FROM events ORDER BY seq", null).use { c ->
            while (c.moveToNext()) {
                when (c.getString(0)) {
                    "run_started" -> incomplete = true
                    "approved" -> incomplete = false
                    "draft" -> Regex("blob=(\\S+)").find(c.getString(1))?.let { lastDraftBlob = it.groupValues[1] }
                }
            }
        }
        if (incomplete) sb.append("Incomplete: 未完了のrunがあります（自動再実行しません）\n")
        history.text = if (sb.isEmpty()) "(なし)" else sb.toString()
        val modelState = if (modelFile.exists()) "モデル取込済み ${modelFile.length()} byte" else "モデル未取込"
        status.text = modelState
    }

    @Deprecated("spike")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        status.text = "取込中…（約2.48GB、数分かかる場合があります）"
        scope.launch {
            val t0 = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                val tmp = File(filesDir, "model.tmp")
                val digest = MessageDigest.getInstance("SHA-256")
                contentResolver.openInputStream(uri)?.use { ins ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 20)
                        while (true) { val n = ins.read(buf); if (n < 0) break; digest.update(buf, 0, n); out.write(buf, 0, n) }
                    }
                } ?: return@withContext "ファイルを開けませんでした"
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                if (sha != EXPECTED_SHA) { tmp.delete(); return@withContext "SHA-256不一致のため中止: $sha" }
                if (modelFile.exists()) modelFile.delete()
                if (!tmp.renameTo(modelFile)) { tmp.delete(); return@withContext "取込失敗: ファイル移動に失敗しました" }
                "取込完了 SHA-256一致 (${(System.currentTimeMillis() - t0) / 1000}秒)"
            }
            log(result); refresh()
        }
    }

    private fun run() {
        if (!modelFile.exists()) { status.text = "先にモデルを取り込んでください"; return }
        val topic = input.text.toString().ifBlank { "週末の過ごし方を考えて" }
        output.text = "実行中…"
        runJob = scope.launch {
            try {
                val tInit0 = System.currentTimeMillis()
                if (engine == null) {
                    engine = withContext(Dispatchers.Default) {
                        Engine(EngineConfig(modelPath = modelFile.path, backend = Backend.CPU(), cacheDir = cacheDir.path))
                            .also { it.initialize() }
                    }
                    log("初期化 ${(System.currentTimeMillis() - tInit0) / 1000.0}秒 / " + metrics("初期化後"))
                }
                appendEvent("run_started", topic)
                val t1 = System.currentTimeMillis()
                val draft = withContext(Dispatchers.Default) {
                    engine!!.createConversation().use { it.sendMessage("次のお題について、日本語で簡潔に案を出してください。\n$topic").toString() }
                }
                log("下書き ${(System.currentTimeMillis() - t1) / 1000.0}秒 / " + metrics("下書き後"))
                // Blob保存後チェックポイント: 本文ファイル先行、Eventは後
                val blob = File(filesDir, "blob-${System.currentTimeMillis()}.txt")
                blob.writeText(draft)
                lastDraftBlob = blob.name
                appendEvent("draft", "blob=${blob.name} sha256=${sha256(draft.toByteArray())}")
                val t2 = System.currentTimeMillis()
                val critique = withContext(Dispatchers.Default) {
                    engine!!.createConversation().use {
                        it.sendMessage("次の案の問題点と改善点を日本語で簡潔に指摘してください。\n$draft").toString()
                    }
                }
                log("批判チェック ${(System.currentTimeMillis() - t2) / 1000.0}秒 / " + metrics("批判後"))
                val cblob = File(filesDir, "blob-critique-${System.currentTimeMillis()}.txt")
                cblob.writeText(critique)
                appendEvent("critique", "blob=${cblob.name} sha256=${sha256(critique.toByteArray())}")
                output.text = "【下書き】\n$draft\n\n【批判チェック】\n$critique"
            } catch (e: CancellationException) {
                appendEvent("cancelled", "ユーザーがキャンセル"); output.text = "キャンセルしました"
            } catch (e: Exception) {
                log("エラー: ${e.message}"); output.text = "エラー: ${e.message}"
            }
            refresh()
        }
    }

    private fun approve() {
        val blob = lastDraftBlob
        if (blob == null || !File(filesDir, blob).exists()) { status.text = "承認対象の下書きがありません"; return }
        var already = false
        db.rawQuery("SELECT payload FROM events WHERE type='approved'", null).use { c ->
            while (c.moveToNext()) if (c.getString(0).contains(blob)) already = true
        }
        if (already) { status.text = "この下書きは承認済みです（重複承認しません）"; return }
        appendEvent("approved", "人間が承認 blob=$blob")
        log("承認を記録しました"); refresh()
    }

    override fun onDestroy() { engine?.close(); scope.cancel(); super.onDestroy() }
}
