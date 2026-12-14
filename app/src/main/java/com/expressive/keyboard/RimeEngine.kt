package com.expressive.keyboard

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch

enum class RimeStatus { IDLE, EXTRACTING, DEPLOYING, READY, ERROR }

data class RimeCandidate(val text: String, val comment: String = "")

data class RimeContextSnapshot(
    val preedit: String,
    val commitTextPreview: String?,
    val selStart: Int,
    val selEnd: Int,
    val cursorPos: Int,
    val isComposing: Boolean,
    val input: String,
    val candidates: List<RimeCandidate>
)

/** Итог одной операции Rime: что вставить в поле, что показать набираемым и какие варианты. */
data class RimeStep(
    val committed: String?,
    val preedit: String,
    val candidates: List<RimeCandidate>,
    val isComposing: Boolean,
    val handled: Boolean,
    val input: String = ""
)

/** Чистая логика Rime без JNI и Android — её проверяют юнит-тесты. */
internal object RimeLogic {
    const val DEFAULT_SCHEMA = "rime_ice"
    const val XK_SPACE = 0x20
    const val XK_BACKSPACE = 0xff08
    const val XK_RETURN = 0xff0d
    private const val EXTRACT_FORMAT = "v1"
    private val SCHEMA_ID = Regex("[A-Za-z0-9_.\\-]+")

    /** Печатные ASCII 0x20..0x7E совпадают с X11 keysym; остальное Rime не отдаём. */
    fun keysymFor(ch: Char): Int? = if (ch.code in 0x20..0x7E) ch.code else null

    fun shouldUseRime(useRime: Boolean, composer: Composer, ready: Boolean, incognito: Boolean = false): Boolean =
        useRime && !incognito && composer == Composer.PINYIN && ready

    fun sanitizeSchema(id: String?): String = id?.trim()?.takeIf { SCHEMA_ID.matches(it) } ?: DEFAULT_SCHEMA

    fun defaultCustomYaml(schemaId: String = DEFAULT_SCHEMA, pageSize: Int = 10): String = buildString {
        append("patch:\n")
        append("  menu/page_size: ").append(pageSize).append('\n')
        append("  schema_list:\n")
        append("    - schema: ").append(sanitizeSchema(schemaId)).append('\n')
    }

    fun installationYaml(syncDir: String): String = "sync_dir: \"" + syncDir.replace("\\", "/").replace("\"", "") + "\"\n"

    fun extractionStamp(assetVersion: String): String = "$EXTRACT_FORMAT#$assetVersion"

    /** Общая папка-обёртка у всех записей архива («rime-ice-nightly/») или "". */
    fun zipRoot(names: List<String>): String {
        val real = names.filter { it.isNotEmpty() && !it.startsWith("__MACOSX") }
        val tops = real.map { it.substringBefore('/') }.toSet()
        if (tops.size != 1) return ""
        val top = tops.first()
        return if (real.all { it.startsWith("$top/") }) "$top/" else ""
    }

    /** Путь записи внутри общей папки; null — каталог, мусор macOS или попытка выйти наружу (zip slip). */
    fun relativeEntry(name: String, root: String): String? {
        if (name.startsWith("__MACOSX") || name.endsWith("/")) return null
        val rel = name.replace('\\', '/').removePrefix(root).trimStart('/')
        if (rel.isEmpty() || rel.split('/').any { it == ".." }) return null
        return rel
    }

    /** Распаковывает архив в [dest], снимая единственную папку-обёртку. Возвращает число файлов. */
    fun extractZip(open: () -> InputStream, dest: File): Int {
        val names = ArrayList<String>()
        ZipInputStream(open().buffered()).use { z ->
            while (true) names += (z.nextEntry ?: break).name
        }
        val root = zipRoot(names)
        val base = dest.canonicalFile
        base.mkdirs()
        var count = 0
        val buf = ByteArray(64 * 1024)
        ZipInputStream(open().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val rel = relativeEntry(e.name, root) ?: continue
                val out = File(base, rel).canonicalFile
                if (!out.path.startsWith(base.path + File.separator)) continue
                out.parentFile?.mkdirs()
                out.outputStream().use { o ->
                    while (true) {
                        val n = z.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                    }
                }
                count++
            }
        }
        return count
    }

    fun parseSchemaPair(line: String): Pair<String, String>? {
        val id = line.substringBefore('\t').trim()
        if (id.isEmpty()) return null
        val name = line.substringAfter('\t', "").trim()
        return id to name.ifEmpty { id }
    }

    fun parseContext(json: String): RimeContextSnapshot? = runCatching {
        val m = MiniJson(json).parse() as Map<*, *>
        fun str(k: String) = m[k] as? String
        fun int(k: String) = (m[k] as? Number)?.toInt() ?: 0
        val candidates = (m["candidates"] as? List<*>).orEmpty().mapNotNull { c ->
            val o = c as? Map<*, *> ?: return@mapNotNull null
            val text = o["text"] as? String ?: return@mapNotNull null
            RimeCandidate(text, o["comment"] as? String ?: "")
        }
        RimeContextSnapshot(
            preedit = str("preedit").orEmpty(),
            commitTextPreview = str("commitTextPreview"),
            selStart = int("selStart"),
            selEnd = int("selEnd"),
            cursorPos = int("cursorPos"),
            isComposing = m["isComposing"] == true,
            input = str("input").orEmpty(),
            candidates = candidates
        )
    }.getOrNull()

    fun toStep(committed: String?, ctx: RimeContextSnapshot?, handled: Boolean): RimeStep = RimeStep(
        committed = committed?.takeIf { it.isNotEmpty() },
        preedit = ctx?.preedit.orEmpty(),
        candidates = ctx?.candidates.orEmpty(),
        isComposing = ctx != null && ctx.isComposing && ctx.preedit.isNotEmpty(),
        handled = handled,
        input = ctx?.input.orEmpty()
    )

    /** Мини-разбор JSON (org.json в юнит-тестах — заглушка). \\uXXXX-пары собираются в эмодзи. */
    private class MiniJson(private val s: String) {
        private var i = 0

        fun parse(): Any? {
            val v = value()
            ws()
            check(i == s.length) { "trailing data" }
            return v
        }

        private fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun value(): Any? {
            ws()
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            check(s.startsWith(word, i)) { "bad literal" }
            i += word.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws()
                val k = str()
                ws()
                check(s[i++] == ':') { "expected :" }
                m[k] = value()
                ws()
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> error("bad object")
                }
            }
        }

        private fun arr(): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                l += value()
                ws()
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> error("bad array")
                }
            }
        }

        private fun str(): String {
            check(s[i++] == '"') { "expected string" }
            val sb = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> when (val e = s[i++]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000c')
                        'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Number {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            val t = s.substring(start, i)
            return t.toLongOrNull() ?: t.toDouble()
        }
    }
}

/** Данные Rime в filesDir: shared (雾凇拼音 из assets), user (userdb, *.custom.yaml), sync. */
internal class RimeDataManager(private val app: Context) {
    val root = File(app.filesDir, "rime")
    val sharedDir = File(root, "shared")
    val userDir = File(root, "user")
    val syncDir = File(root, "sync")
    private val stampFile = File(root, "shared.stamp")

    /** sha256 из rime_ice.version (его пишет fetch_deps.py), иначе размер архива. null — архива в APK нет. */
    fun assetVersion(): String? {
        val am = app.assets
        val meta = runCatching { am.open(VERSION_ASSET).bufferedReader().use { it.readText() } }.getOrNull()
        meta?.let { Regex("\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\"").find(it)?.groupValues?.get(1) }?.let { return it }
        runCatching { am.openFd(ZIP_ASSET).use { return "size-" + it.length } }
        return runCatching { am.open(ZIP_ASSET).close(); "present" }.getOrNull()
    }

    /** Распаковать словари, если их нет или в APK другая версия. true — файлы обновились, нужен полный деплой. */
    fun ensureExtracted(): Boolean {
        val version = assetVersion() ?: error("assets/rime/rime_ice.zip missing (run tools/rime/fetch_deps.py)")
        val stamp = RimeLogic.extractionStamp(version)
        if (stampFile.isFile && stampFile.readText() == stamp && File(sharedDir, "default.yaml").isFile) return false
        root.mkdirs()
        val tmp = File(root, "shared.tmp")
        tmp.deleteRecursively()
        val count = RimeLogic.extractZip({ app.assets.open(ZIP_ASSET) }, tmp)
        check(File(tmp, "default.yaml").isFile && File(tmp, "rime_ice.schema.yaml").isFile) {
            "rime_ice.zip has no default.yaml / rime_ice.schema.yaml ($count files)"
        }
        copyOpencc(File(tmp, "opencc"))
        sharedDir.deleteRecursively()
        check(tmp.renameTo(sharedDir)) { "cannot move $tmp to $sharedDir" }
        stampFile.writeText(stamp)
        return true
    }

    /** OpenCC (s2t.json и др.) для переключателя traditionalization: в архиве rime-ice их нет. */
    private fun copyOpencc(dest: File) {
        val names = runCatching { app.assets.list(OPENCC_ASSETS) }.getOrNull().orEmpty()
        if (names.isEmpty()) return
        dest.mkdirs()
        for (n in names) app.assets.open("$OPENCC_ASSETS/$n").use { i -> File(dest, n).outputStream().use { i.copyTo(it) } }
    }

    fun ensureUserConfig(schemaId: String) {
        userDir.mkdirs()
        syncDir.mkdirs()
        val custom = File(userDir, "default.custom.yaml")
        if (!custom.exists()) custom.writeText(RimeLogic.defaultCustomYaml(schemaId))
        val installation = File(userDir, "installation.yaml")
        if (!installation.exists()) installation.writeText(RimeLogic.installationYaml(syncDir.absolutePath))
    }

    companion object {
        const val ZIP_ASSET = "rime/rime_ice.zip"
        const val VERSION_ASSET = "rime/rime_ice.version"
        const val OPENCC_ASSETS = "rime/opencc"
    }
}

/**
 * Движок Rime (雾凇拼音). Все обращения к librime идут по очереди через один поток «rime-engine».
 * Нажатия ждут результата синхронно (<1 мс): порядок букв при быстром наборе сохраняется, ничего не отменяется.
 * Пока движок распаковывается или развёртывается, [ready] = false и клавиатура пишет встроенным пиньинем.
 */
object RimeEngine {
    private const val TAG = "RimeEngine"
    private const val APP_NAME = "rime.expressive"
    private const val MAX_CANDIDATES = 60
    private const val CALL_TIMEOUT_MS = 500L
    const val OPTION_TRADITIONAL = "traditionalization"

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "rime-engine").apply { isDaemon = true } }
    val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val main by lazy { Handler(Looper.getMainLooper()) }

    var status by mutableStateOf(RimeStatus.IDLE)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var schemas by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set
    var currentSchemaId by mutableStateOf<String?>(null)
        private set
    @Volatile var ready = false
        private set

    @Volatile private var started = false
    @Volatile private var wantedSchema = RimeLogic.DEFAULT_SCHEMA
    @Volatile private var wantedTraditional: Boolean? = null
    @Volatile private var appContext: Context? = null

    // только поток rime-engine
    private var initialized = false
    private var session = 0L

    /** Запустить (один раз) распаковку и деплой; повторные вызовы только меняют схему/繁体. Главный поток. */
    fun prepare(context: Context, schemaId: String = RimeLogic.DEFAULT_SCHEMA, traditional: Boolean? = null) {
        wantedSchema = RimeLogic.sanitizeSchema(schemaId)
        if (traditional != null) wantedTraditional = traditional
        if (appContext == null) appContext = context.applicationContext
        if (!RimeNative.loaded) {
            publish(RimeStatus.ERROR, "libmaterialboard_rime.so not loaded")
            return
        }
        if (!started) {
            started = true
            ready = false
            scope.launch { bootstrap(force = false) }
            return
        }
        if (ready) scope.launch { if (session != 0L) applyWanted() }
    }

    fun redeploy(context: Context, onDone: ((Boolean) -> Unit)? = null) {
        if (appContext == null) appContext = context.applicationContext
        if (!RimeNative.loaded) {
            publish(RimeStatus.ERROR, "libmaterialboard_rime.so not loaded")
            main.post { onDone?.invoke(false) }
            return
        }
        started = true
        ready = false
        publish(RimeStatus.DEPLOYING, null)
        scope.launch {
            val ok = bootstrap(force = true)
            main.post { onDone?.invoke(ok) }
        }
    }

    /** Задел для фазы B: синхронизация userdb с sync_dir. */
    fun syncUserData(onDone: ((Boolean) -> Unit)? = null) {
        scope.launch {
            val ok = initialized && RimeNative.nativeSyncUserData()
            main.post { onDone?.invoke(ok) }
        }
    }

    fun selectSchema(schemaId: String) {
        wantedSchema = RimeLogic.sanitizeSchema(schemaId)
        if (ready) scope.launch { if (session != 0L) applyWanted() }
    }

    fun setTraditional(enabled: Boolean) {
        wantedTraditional = enabled
        if (ready) executor.execute { if (session != 0L) RimeNative.nativeSetOption(session, OPTION_TRADITIONAL, enabled) }
    }

    fun processChar(ch: Char): RimeStep? {
        val key = RimeLogic.keysymFor(ch) ?: return null
        return call { step(RimeNative.nativeProcessKey(session, key, 0)) }
    }

    fun processBackspace(): RimeStep? = call { step(RimeNative.nativeProcessKey(session, RimeLogic.XK_BACKSPACE, 0)) }

    fun processSpace(): RimeStep? = call { step(RimeNative.nativeProcessKey(session, RimeLogic.XK_SPACE, 0)) }

    /** Enter вставляет набранную латиницу как есть; если Rime его не обработал — коммит композиции. */
    fun processEnter(): RimeStep? = call {
        val first = step(RimeNative.nativeProcessKey(session, RimeLogic.XK_RETURN, 0))
        if (!first.isComposing) return@call first
        RimeNative.nativeCommitComposition(session)
        val second = step(true)
        second.copy(committed = (first.committed.orEmpty() + second.committed.orEmpty()).ifEmpty { null })
    }

    fun selectCandidate(index: Int): RimeStep? = call { step(RimeNative.nativeSelectCandidate(session, index)) }

    /** Удалить вариант из userdb (долгое нажатие «забыть слово»). */
    fun deleteCandidate(index: Int): RimeStep? = call { step(RimeNative.nativeDeleteCandidate(session, index)) }

    fun commitComposition(): RimeStep? = call {
        RimeNative.nativeCommitComposition(session)
        step(true)
    }

    /** Сбросить набор, не дожидаясь ответа: следующая задача в очереди всё равно выполнится после него. */
    fun clearComposition() {
        if (!ready) return
        executor.execute { if (session != 0L) RimeNative.nativeClearComposition(session) }
    }

    // ------------------------------------------------------------------ поток rime-engine

    private fun <T : Any> call(block: () -> T): T? {
        if (!ready) return null
        return try {
            executor.submit(Callable<T?> { if (ready && ensureSession()) block() else null })
                .get(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "rime call failed: $t")
            null
        }
    }

    private fun step(handled: Boolean): RimeStep {
        val committed = RimeNative.nativeGetCommitText(session)
        val ctx = RimeNative.nativeGetContextJson(session, MAX_CANDIDATES)?.let(RimeLogic::parseContext)
        return RimeLogic.toStep(committed, ctx, handled)
    }

    private fun ensureSession(): Boolean {
        if (session != 0L && RimeNative.nativeFindSession(session)) return true
        session = RimeNative.nativeCreateSession()
        if (session == 0L) return false
        applyWanted()
        return true
    }

    private fun applyWanted() {
        val s = session
        val want = wantedSchema
        if (RimeNative.nativeGetCurrentSchema(s) != want && !RimeNative.nativeSelectSchema(s, want)) {
            Log.w(TAG, "schema $want is not deployed")
        }
        wantedTraditional?.let { RimeNative.nativeSetOption(s, OPTION_TRADITIONAL, it) }
        val current = RimeNative.nativeGetCurrentSchema(s)
        main.post { currentSchemaId = current }
    }

    private fun bootstrap(force: Boolean): Boolean {
        ready = false
        val app = appContext ?: return false
        return try {
            val data = RimeDataManager(app)
            publish(RimeStatus.EXTRACTING, null)
            val extracted = data.ensureExtracted()
            data.ensureUserConfig(wantedSchema)
            publish(RimeStatus.DEPLOYING, null)
            if (session != 0L) {
                RimeNative.nativeDestroySession(session)
                session = 0L
            }
            if (initialized && force) {
                RimeNative.nativeFinalize()
                initialized = false
            }
            if (!initialized) {
                check(RimeNative.nativeSetup(data.sharedDir.absolutePath, data.userDir.absolutePath, APP_NAME, BuildConfig.VERSION_NAME)) {
                    "rime setup failed"
                }
                initialized = true
            }
            val t0 = SystemClock.elapsedRealtime()
            val deployed = RimeNative.nativeDeploy(extracted || force)
            Log.i(TAG, "deploy ok=$deployed fullCheck=${extracted || force} in ${SystemClock.elapsedRealtime() - t0} ms")
            check(ensureSession()) { "cannot create Rime session" }
            val list = RimeNative.nativeGetSchemaList().mapNotNull(RimeLogic::parseSchemaPair)
            val current = RimeNative.nativeGetCurrentSchema(session)
            ready = true
            main.post {
                schemas = list
                currentSchemaId = current
                status = RimeStatus.READY
                errorMessage = if (deployed) null else "deploy reported failure (logcat: RimeJNI)"
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "bootstrap failed", t)
            ready = false
            publish(RimeStatus.ERROR, t.message ?: t.javaClass.simpleName)
            false
        }
    }

    private fun publish(s: RimeStatus, error: String?) {
        main.post {
            status = s
            errorMessage = error
        }
    }
}
