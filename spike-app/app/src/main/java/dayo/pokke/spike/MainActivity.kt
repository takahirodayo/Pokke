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
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
    private var downloadJob: Job? = null
    private lateinit var runButton: Button
    private lateinit var importButton: Button
    private lateinit var downloadButton: Button
    private lateinit var deleteModelButton: Button
    private lateinit var downloadProgress: ProgressBar
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    companion object {
        const val EXPECTED_SHA = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
        const val EXPECTED_SIZE = 2481831936L
        const val MODEL_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/ee5aff3ceb300961612fa38b314dd4ff8dfabea0/gemma-4-E2B-it.litertlm"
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
        downloadButton = btn("Gemmaモデルをダウンロード（約2.48 GB）") { startModelDownload() }
        deleteModelButton = btn("モデル関連ファイルを削除") { confirmDeleteModelFiles() }
        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            visibility = android.view.View.GONE
        }.also { col.addView(it) }
        tv("モデル読込先: ${modelFile.absolutePath}")
        tv("配布元: Hugging Face / LiteRT Community（固定Revision）")
        input = EditText(this).apply { hint = "お題を入力（例: 週末のゴルフ練習計画を考えて）"; minLines = 2 }
        col.addView(input)
        runButton = btn("2. 実行（下書き→批判チェック）") { run() }
        btn("キャンセル") {
            if (downloadJob?.isActive == true) {
                downloadJob?.cancel()
            } else {
                runJob?.cancel()
            }
            log("キャンセル要求を受け付けました")
        }
        output = tv("")
        btn("3. 承認する") { approve() }
        tv("履歴:")
        history = tv("")
        setContentView(root)
        runButton.isEnabled = false; importButton.isEnabled = false; downloadButton.isEnabled = false; deleteModelButton.isEnabled = false
        refresh()
        scope.launch {
            val msg = withContext(Dispatchers.IO) { recoverModel() }
            recoveryDone = true
            modelUsable = withContext(Dispatchers.IO) { isValidModel(modelFile) }
            if (!modelUsable && (modelFile.exists() || File(modelDir, "model.bak").exists())) recoveryError = msg ?: "モデルが正常ではありません"
            if (modelUsable && File(modelDir, "model.bak").exists()) recoveryError = msg ?: "バックアップが残っています（保全中）"
            importButton.isEnabled = true
            downloadButton.isEnabled = !modelUsable
            deleteModelButton.isEnabled = hasModelArtifacts()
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

    private fun startModelDownload() {
        if (!recoveryDone || importing || runJob?.isActive == true) {
            status.text = "Recovery中または実行中です"
            return
        }
        if (modelUsable) {
            status.text = "検証済みモデルが既にあります"
            return
        }
        importing = true
        downloadButton.isEnabled = false
        importButton.isEnabled = false
        runButton.isEnabled = false
        downloadProgress.visibility = android.view.View.VISIBLE
        downloadProgress.progress = 0
        downloadJob = scope.launch {
            try {
                val message = withContext(Dispatchers.IO) {
                    downloadModelFile { downloaded ->
                        val p = ((downloaded.toDouble() / EXPECTED_SIZE) * 1000).toInt().coerceIn(0, 1000)
                        runOnUiThread {
                            downloadProgress.progress = p
                            status.text = "モデル取得中: ${downloaded / (1024 * 1024)} / ${EXPECTED_SIZE / (1024 * 1024)} MB"
                        }
                    }
                }
                modelUsable = withContext(Dispatchers.IO) { isValidModel(modelFile) }
                recoveryError = if (modelUsable) null else "ダウンロード後の検証に失敗しました"
                status.text = if (modelUsable) message else recoveryError
                if (modelUsable) downloadProgress.progress = 1000
            } catch (e: CancellationException) {
                status.text = "ダウンロードを中断しました。次回は続きから再開します"
                throw e
            } catch (e: Exception) {
                status.text = "ダウンロード失敗: ${e.message}（再試行できます）"
            } finally {
                importing = false
                downloadButton.isEnabled = !modelUsable
                deleteModelButton.isEnabled = hasModelArtifacts()
                importButton.isEnabled = true
                runButton.isEnabled = modelUsable
                refresh()
            }
        }
    }

    // Delete only model payload/transaction files. Trace, DB, blobs and other app data are untouched.
    private fun modelArtifactFiles(): List<File> = listOf(
        modelFile,
        File(modelDir, "gemma-4-E2B-it.litertlm.part"),
        File(modelDir, "model.bak"),
        File(modelDir, "model.tmp")
    )

    private fun hasModelArtifacts(): Boolean = modelArtifactFiles().any { it.exists() }

    private fun confirmDeleteModelFiles() {
        if (!recoveryDone || importing || runJob?.isActive == true) {
            status.text = "ダウンロード・推論・Recovery中は削除できません"
            return
        }
        if (!hasModelArtifacts()) {
            status.text = "削除対象のモデルファイルはありません"
            deleteModelButton.isEnabled = false
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("モデル関連ファイルを削除")
            .setMessage("モデル本体・未完了ダウンロード・バックアップを削除します。Trace、DB、生成履歴は削除しません。削除後は再ダウンロードが必要です。")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("削除") { _, _ -> deleteModelFiles() }
            .show()
    }

    private fun deleteModelFiles() {
        if (!recoveryDone || importing || runJob?.isActive == true) {
            status.text = "処理中のため削除を中止しました"
            return
        }
        deleteModelButton.isEnabled = false
        downloadButton.isEnabled = false
        importButton.isEnabled = false
        runButton.isEnabled = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    engine?.close()
                    engine = null
                    val failures = mutableListOf<String>()
                    modelArtifactFiles().forEach { file ->
                        if (file.exists() && !file.delete() && file.exists()) failures += file.name
                    }
                    val remaining = modelArtifactFiles().filter { it.exists() }.map { it.name }
                    if (failures.isNotEmpty() || remaining.isNotEmpty()) {
                        "削除未完了: " + (failures + remaining).distinct().joinToString()
                    } else {
                        modelUsable = false
                        "モデル関連ファイルを削除しました。Trace・DB・生成履歴は保持しています"
                    }
                } catch (e: Exception) {
                    "削除失敗: ${e.message}"
                }
            }
            if (!hasModelArtifacts()) modelUsable = false
            downloadButton.isEnabled = recoveryDone && !modelUsable && !importing
            importButton.isEnabled = recoveryDone && !importing
            deleteModelButton.isEnabled = recoveryDone && !importing && hasModelArtifacts()
            runButton.isEnabled = recoveryDone && modelUsable && !importing
            status.text = result
            refresh()
        }
    }

    private suspend fun downloadModelFile(onProgress: (Long) -> Unit): String {
        val part = File(modelDir, "gemma-4-E2B-it.litertlm.part")
        if (!modelDir.exists() && !modelDir.mkdirs()) error("保存先を作成できません")
        if (part.length() > EXPECTED_SIZE) part.delete()
        var existing = part.length()
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30000
            readTimeout = 60000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Pokke-Android-Spike/0.1")
            if (existing > 0) setRequestProperty("Range", "bytes=${existing}-")
        }
        try {
            val code = connection.responseCode
            if (code == 416 && existing == EXPECTED_SIZE) {
                if (isValidModel(part)) {
                    installDownloadedModel(part)
                    return "既存のダウンロードを検証して配置しました"
                }
                part.delete()
                error("サーバー範囲応答が不正です。再試行してください")
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                error("HTTP $code")
            }
            val append = code == HttpURLConnection.HTTP_PARTIAL
            if (existing > 0 && !append) existing = 0L
            if (append) {
                val range = connection.getHeaderField("Content-Range") ?: ""
                if (!range.startsWith("bytes $existing-")) error("再開位置が一致しません: $range")
            }
            connection.inputStream.use { input ->
                val outputStream = if (append) java.io.FileOutputStream(part, true) else part.outputStream()
                outputStream.use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    var total = if (append) existing else 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        total += count
                        if (total > EXPECTED_SIZE) error("取得サイズが期待値を超えました")
                        onProgress(total)
                    }
                    output.fd.sync()
                }
            }
        } finally {
            connection.disconnect()
        }
        if (part.length() != EXPECTED_SIZE) error("サイズ不一致: ${part.length()} / $EXPECTED_SIZE byte。再試行で続きから取得できます")
        if (fileSha(part) != EXPECTED_SHA) {
            part.delete()
            error("SHA-256不一致。破損ファイルを削除しました")
        }
        installDownloadedModel(part)
        return "モデルを取得・検証しました（SHA-256一致）"
    }

    private fun installDownloadedModel(part: File) {
        val backup = File(modelDir, "model.bak")
        if (modelFile.exists()) {
            if (backup.exists() && !backup.delete()) error("既存バックアップを整理できません")
            if (!modelFile.renameTo(backup)) error("既存モデルを保全できません")
        }
        if (!part.renameTo(modelFile)) {
            if (backup.exists()) backup.renameTo(modelFile)
            error("検証済みモデルを配置できません")
        }
        if (!isValidModel(modelFile)) {
            modelFile.delete()
            if (backup.exists()) backup.renameTo(modelFile)
            error("配置後の再検証に失敗しました")
        }
        backup.delete()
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
                downloadButton.isEnabled = recoveryDone && !modelUsable && !importing
                deleteModelButton.isEnabled = recoveryDone && !importing && runJob?.isActive != true && hasModelArtifacts()
                refresh()
            }
        }
    }

    private fun fileSha(f: File): String? = try {
        val d = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 20)
        f.inputStream().use { ins -> while (true) { val n = ins.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
        d.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { null }
    private fun isValidModel(f: File) = f.exists() && f.length() == EXPECTED_SIZE && fileSha(f) == EXPECTED_SHA
    private fun recoverModel(): String? {
        val bak = File(modelDir, "model.bak"); val tmp = File(modelDir, "gemma-4-E2B-it.litertlm.part")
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
