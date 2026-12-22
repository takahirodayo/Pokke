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
import java.io.PrintWriter
import java.io.StringWriter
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
    private var lastRunId: String? = null
    private var runJob: Job? = null
    private var recoveryDone = false
    private var modelUsable = false
    private var recoveryError: String? = null
    private var importing = false
    private lateinit var runButton: Button
    private lateinit var importButton: Button
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    companion object {
        const val EXPECTED_SHA = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
    }

    private val modelDir get() = getExternalFilesDir(null) ?: filesDir
    private val modelFile get() = File(modelDir, "gemma-4-E2B-it.litertlm")
    private val crashReportFile get() = File(filesDir, "startup-crash.txt")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        installCrashHandler()
        if (crashReportFile.exists()) {
            showCrashReportScreen()
            return
        }
        db = SQLiteDatabase.openOrCreateDatabase(File(filesDir, "spike.db"), null)
        db.rawQuery("PRAGMA journal_mode=WAL", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)
        }
        db.execSQL("CREATE TABLE IF NOT EXISTS events(seq INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, payload TEXT, sha256 TEXT, created_at INTEGER)")

        val root = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        root.addView(col)
        fun tv(t: String) = TextView(this).apply { text = t; textSize = 15f }.also { col.addView(it) }
        fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }.also { col.addView(it) }

        tv("Pokke Spike：下書きも批判チェックも同じモデル（Gemma 4 E2B）の役割切替です。独立した複数AIではありません。")
        status = tv("")
        importButton = btn("モデルファイルを再確認") {
            if (!recoveryDone || importing || runJob?.isActive == true) {
                status.text = "実行中またはRecovery中です"
            } else {
                importButton.isEnabled = false
                scope.launch {
                    modelUsable = withContext(Dispatchers.IO) { isValidModel(modelFile) }
                    recoveryError = if (modelUsable) null else "モデルが見つからないか、SHA-256／サイズが一致しません"
                    runButton.isEnabled = modelUsable
                    importButton.isEnabled = true
                    refresh()
                }
            }
        }
        tv("モデル読込先: ${modelFile.absolutePath}")
        input = EditText(this).apply { hint = "お題を入力（例: 週末のゴルフ練習計画を考えて）"; minLines = 2 }
        col.addView(input)
        runButton = btn("2. 実行（下書き→批判チェック）") { run() }
        btn("キャンセル") { runJob?.cancel(); log("キャンセル要求（推論中は即時停止しない場合があります）") }
        output = tv("")
        btn("3. 承認する") { approve() }
        tv("履歴:")
        history = tv("")
        setContentView(root)
        runButton.isEnabled = false; importButton.isEnabled = false
        refresh()
        scope.launch {
            val msg = withContext(Dispatchers.IO) { recoverModel() }
            recoveryDone = true
            modelUsable = withContext(Dispatchers.IO) { isValidModel(modelFile) }
            if (!modelUsable && (modelFile.exists() || File(modelDir, "model.bak").exists())) recoveryError = msg ?: "モデルが正常ではありません"
            if (modelUsable && File(filesDir, "model.bak").exists()) recoveryError = msg ?: "バックアップが残っています（保全中）"
            importButton.isEnabled = true
            runButton.isEnabled = modelUsable
            if (msg != null) appendEvent("log", msg)
            refresh()
        }
    }

    // Persist uncaught startup/runtime exceptions so a crash can be diagnosed without ADB.
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val writer = StringWriter()
                PrintWriter(writer).use {
                    it.println("Pokke Spike crash diagnostic")
                    it.println("time=${System.currentTimeMillis()}")
                    it.println("thread=${thread.name}")
                    error.printStackTrace(it)
                }
                crashReportFile.writeText(writer.toString())
            } catch (_: Throwable) {
                // Preserve the original crash even if diagnostic persistence fails.
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    // On the next launch, show the saved report before touching SQLite or model recovery.
    private fun showCrashReportScreen() {
        val report = try {
            crashReportFile.readText()
        } catch (e: Exception) {
            "診断ログを読み取れません: ${e.message}"
        }
        val root = ScrollView(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        root.addView(column)
        column.addView(TextView(this).apply {
            text = "前回のPokke Spike起動中に例外が発生しました。診断ログを共有してください。"
            textSize = 18f
        })
        column.addView(TextView(this).apply {
            text = report
            textSize = 12f
            setTextIsSelectable(true)
        })
        column.addView(Button(this).apply {
            text = "診断ログを共有"
            setOnClickListener {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Pokke Spike 起動クラッシュ診断")
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                startActivity(Intent.createChooser(send, "診断ログを共有"))
            }
        })
        column.addView(Button(this).apply {
            text = "ログを削除して再起動"
            setOnClickListener {
                crashReportFile.delete()
                val launch = packageManager.getLaunchIntentForPackage(packageName)
                if (launch != null) startActivity(launch)
                finish()
            }
        })
        setContentView(root)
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

    private data class RunState(var started:Boolean=false,var completed:Boolean=false,var cancelled:Boolean=false,var failed:Boolean=false,
        var approved:Boolean=false,var terminalCount:Int=0,var draftBlob:String?=null,var draftSha:String?=null,var critiqueBlob:String?=null,var critiqueSha:String?=null)
    private fun runStates(): LinkedHashMap<String,RunState> {
        val map=LinkedHashMap<String,RunState>()
        db.rawQuery("SELECT type,payload FROM events ORDER BY seq",null).use{c->
            while(c.moveToNext()){
                val type=c.getString(0); val payload=c.getString(1)
                val runId=Regex("runId=(\\S+)").find(payload)?.groupValues?.get(1) ?: continue
                val st=map.getOrPut(runId){RunState()}
                when(type){
                    "run_started"->st.started=true
                    "run_completed"->{st.completed=true;st.terminalCount++}
                    "cancelled"->{st.cancelled=true;st.terminalCount++}
                    "failed"->{st.failed=true;st.terminalCount++}
                    "approved"->st.approved=true
                    "draft"->{st.draftBlob=Regex("blob=(\\S+)").find(payload)?.groupValues?.get(1);st.draftSha=Regex("sha256=(\\S+)").find(payload)?.groupValues?.get(1)}
                    "critique"->{st.critiqueBlob=Regex("blob=(\\S+)").find(payload)?.groupValues?.get(1);st.critiqueSha=Regex("sha256=(\\S+)").find(payload)?.groupValues?.get(1)}
                }
            }
        }
        return map
    }
    private fun refresh() {
        val sb=StringBuilder()
        db.rawQuery("SELECT seq,type,payload FROM events ORDER BY seq",null).use{c->
            while(c.moveToNext()) sb.append("#${c.getLong(0)} ${c.getString(1)}: ${c.getString(2).take(120)}\n")
        }
        for((runId,st) in runStates()){
            val state=when{st.terminalCount>1->"TerminalConflict";st.completed->"Completed";st.cancelled->"Cancelled";st.failed->"Failed";st.started->"Incomplete";else->"Unknown"}
            sb.append("Run $runId: $state / ${if(st.approved)"承認済み" else "未承認"}\n")
            lastRunId=runId
        }
        history.text=if(sb.isEmpty())"(なし)" else sb.toString()
        status.text = recoveryError ?: if (!recoveryDone) "Recovery確認中…" else if (modelUsable) "モデル利用可能 ${modelFile.length()} byte" else if (modelFile.exists()) "モデルはありますが正常ではありません" else "モデル未取込"
    }

    private fun run() {
        if (!recoveryDone) { status.text = "Recovery完了まで実行できません"; return }
        if (!modelUsable) { status.text = "正常なモデルがありません。先に取り込んでください"; return }
        if (runJob?.isActive == true || importing) { status.text = "実行中または取込中です"; return }
        runButton.isEnabled = false; importButton.isEnabled = false
        val topic = input.text.toString().ifBlank { "週末の過ごし方を考えて" }
        output.text = "実行中…"
        val runId = "run-${System.currentTimeMillis()}-${(0..999999).random()}"
        runJob = scope.launch {
            var started = false; var terminalWriteStarted = false
            try {
                val tInit0 = System.currentTimeMillis()
                if (engine == null) {
                    engine = withContext(Dispatchers.Default) {
                        Engine(EngineConfig(modelPath = modelFile.path, backend = Backend.CPU(), cacheDir = cacheDir.path))
                            .also { it.initialize() }
                    }
                    log("初期化 ${(System.currentTimeMillis() - tInit0) / 1000.0}秒 / " + metrics("初期化後"))
                }
                lastRunId = runId; appendEvent("run_started", "runId=$runId topic=$topic"); started = true
                val t1 = System.currentTimeMillis()
                val draft = withContext(Dispatchers.Default) {
                    engine!!.createConversation().use { it.sendMessage("次のお題について、日本語で簡潔に案を出してください。\n$topic").toString() }
                }
                log("下書き ${(System.currentTimeMillis() - t1) / 1000.0}秒 / " + metrics("下書き後"))
                // Blob保存後チェックポイント: 本文ファイル先行、Eventは後
                val blob = File(filesDir, "blob-$runId.txt")
                blob.writeText(draft)
                appendEvent("draft", "runId=$runId blob=${blob.name} sha256=${sha256(draft.toByteArray())}")
                val t2 = System.currentTimeMillis()
                val critique = withContext(Dispatchers.Default) {
                    engine!!.createConversation().use {
                        it.sendMessage("次の案の問題点と改善点を日本語で簡潔に指摘してください。\n$draft").toString()
                    }
                }
                log("批判チェック ${(System.currentTimeMillis() - t2) / 1000.0}秒 / " + metrics("批判後"))
                val cblob = File(filesDir, "blob-critique-$runId.txt")
                cblob.writeText(critique)
                appendEvent("critique", "runId=$runId blob=${cblob.name} sha256=${sha256(critique.toByteArray())}")
                terminalWriteStarted = true; appendEvent("run_completed", "runId=$runId")
                output.text = "【下書き】\n$draft\n\n【批判チェック】\n$critique"
            } catch (e: CancellationException) {
                if (started && !terminalWriteStarted) { terminalWriteStarted = true; try { appendEvent("cancelled", "runId=$runId ユーザーがキャンセル") } catch (_: Exception) {} }; output.text = "キャンセルしました"
            } catch (e: Exception) {
                if (started && !terminalWriteStarted) { terminalWriteStarted = true; try { appendEvent("failed", "runId=$runId error=${e.message}") } catch (_: Exception) {} }; log("エラー: ${e.message}"); output.text = "エラー: ${e.message}"
            } finally {
                runButton.isEnabled = recoveryDone && modelUsable && !importing
                importButton.isEnabled = recoveryDone && !importing
                refresh()
            }
        }
    }

    private fun fileSha(f: File): String? = try {
        val d = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 20)
        f.inputStream().use { ins -> while (true) { val n = ins.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
        d.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { null }
    private fun isValidModel(f: File) = f.exists() && f.length() == 2481831936L && fileSha(f) == EXPECTED_SHA
    private fun recoverModel(): String? {
        val bak = File(filesDir, "model.bak"); val tmp = File(filesDir, "model.tmp")
        val modelOk = isValidModel(modelFile)
        if (modelOk) { tmp.delete(); return if (bak.exists()) "モデル正常。バックアップが残っています（保全中）" else null }
        if (bak.exists() && isValidModel(bak)) {
            if (modelFile.exists() && !modelFile.delete()) return "モデル復旧失敗: 破損モデルを削除できません。バックアップ保全中"
            if (!bak.renameTo(modelFile)) return "モデル復旧失敗: バックアップを配置できません。バックアップ保全中"
            tmp.delete()
            return if (isValidModel(modelFile)) "バックアップからモデルを復元しました" else "モデル復旧失敗: 復元後検証に失敗"
        }
        return if (modelFile.exists() || bak.exists()) "モデルが正常ではありません（保全中、取込し直してください）" else null
    }
    private fun approve() {
        val runId = lastRunId ?: run { status.text = "承認対象のRunがありません"; return }
        val st = runStates()[runId] ?: run { status.text = "対象Runが存在しません"; return }
        fun reject(reason: String) { status.text = "承認拒否: $reason" }
        if (!st.completed || st.cancelled || st.failed || st.terminalCount != 1) return reject("Runが正常完了で一意ではありません")
        if (st.draftBlob == null) return reject("draft Eventがありません")
        if (st.critiqueBlob == null) return reject("critique Eventがありません")
        val draftFile = File(filesDir, st.draftBlob!!)
        val critiqueFile = File(filesDir, st.critiqueBlob!!)
        if (!draftFile.exists()) return reject("draft Blobがありません")
        if (!critiqueFile.exists()) return reject("critique Blobがありません")
        if (sha256(draftFile.readBytes()) != st.draftSha) return reject("draft BlobのSHA-256不一致")
        if (sha256(critiqueFile.readBytes()) != st.critiqueSha) return reject("critique BlobのSHA-256不一致")
        if (st.approved) return reject("このRunは承認済みです")
        appendEvent("approved", "runId=$runId blob=${st.draftBlob} at=${System.currentTimeMillis()}")
        log("承認を記録しました"); refresh()
    }

    override fun onDestroy() { engine?.close(); scope.cancel(); super.onDestroy() }
}
