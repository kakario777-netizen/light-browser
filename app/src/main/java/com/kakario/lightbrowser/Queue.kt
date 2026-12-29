package com.kakario.lightbrowser

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 받기 대기열: 요청은 파일에 목록으로만 적어 두고, 일하는 쪽은 앱 전체에서 딱 하나.
 * 작품 받기·예약·테스트·목록 전부 받기가 모두 이 한 줄에 서서 하나씩 돈다.
 * 앱이 꺼져도 목록은 파일에 남아 있어서 하던 것부터 이어 받음.
 */
object Queue {
    const val ONE = "one"
    const val FULL = "full"
    const val SCHED = "sched"
    const val TEST = "test"
    private const val WORK = "lb-queue"
    const val NOTE = 4100

    /** 멈추라는 신호 (일부러 Exception이 아님: 중간의 catch에 안 걸리고 끝까지 빠져나오게) */
    class Stopped : Throwable()

    class Req(
        val qid: Long, val kind: String, val id: Long = 0, val post: String = "", val folder: String = "",
        val ftp: Boolean = false, var fail: String = "",
        var cur: String = "",       // 지금 받는 글과, 그 글에서 앱이 꺼진 횟수
        var tries: Int = 0,
        var got: Int = 0,           // 몇 장 빠진 채 저장된 작품: 그때 받은 장수 (다시 받을 때 더 많이 받았으면 바꿔 넣음)
    ) {
        fun toJson() = JSONObject().put("q", qid).put("k", kind).put("id", id).put("p", post).put("f", folder)
            .put("ftp", ftp).put("fail", fail).put("cur", cur).put("t", tries).put("got", got)
        fun same(o: Req) = kind == o.kind && id == o.id && post == o.post
    }

    private var items: MutableList<Req>? = null
    private var lastQid = 0L
    private val main = Handler(Looper.getMainLooper())
    val lock = ReentrantLock()

    @Volatile var current: Long = 0; private set
    @Volatile var nowText = ""; private set
    @Volatile private var cancelQid = 0L
    @Volatile private var workerStopped: () -> Boolean = { false }

    private fun file(ctx: Context) = File(ctx.filesDir, "queue.json")

    private fun load(ctx: Context): MutableList<Req> = items ?: (try {
        val a = JSONArray(file(ctx).readText())
        MutableList(a.length()) { i -> a.getJSONObject(i).let { o ->
            Req(o.getLong("q"), o.getString("k"), o.optLong("id"), o.optString("p"), o.optString("f"), o.optBoolean("ftp"),
                o.optString("fail"), o.optString("cur"), o.optInt("t"), o.optInt("got")) } }
    } catch (e: Exception) { mutableListOf() }).also { items = it }

    /** 쓰다가 꺼져도 목록이 깨지지 않게 임시 파일에 쓰고 바꿔치기 */
    private fun save(ctx: Context) {
        try {
            val t = File(ctx.filesDir, "queue.tmp")
            t.writeText(JSONArray(load(ctx).map { it.toJson() }).toString())
            t.renameTo(file(ctx))
        } catch (e: Exception) {}
    }

    @Synchronized fun list(ctx: Context): List<Req> = load(ctx).toList()
    @Synchronized fun waiting(ctx: Context) = load(ctx).count { it.fail.isEmpty() }
    fun busy(ctx: Context) = current != 0L || waiting(ctx) > 0

    /** 줄 세우기. 이미 줄에 있으면 또 넣지 않음. 앞에 남은 개수를 돌려줌 */
    fun add(ctx: Context, kind: String, id: Long = 0, post: String = "", folder: String = "", ftp: Boolean = false): Int {
        val before = synchronized(this) {
            val l = load(ctx)
            lastQid = maxOf(lastQid + 1, System.currentTimeMillis())
            val r = Req(lastQid, kind, id, post, folder, ftp)
            l.removeAll { it.same(r) && it.fail.isNotEmpty() }
            val at = l.indexOfFirst { it.same(r) }
            if (at < 0) { l.add(r); save(ctx) }
            order(ctx).indexOfFirst { it.same(r) }.coerceAtLeast(0)
        }
        kick(ctx)
        return before
    }

    /** 도는 순서: 작품 받기·예약이 먼저, 오래 걸리는 '목록 전부 받기'는 그다음 (작품 하나 끝날 때마다 비켜 줌) */
    @Synchronized fun order(ctx: Context): List<Req> {
        val l = load(ctx).filter { it.fail.isEmpty() }
        val now = l.filter { it.qid == current }
        val rest = l.filter { it.qid != current }
        return now + rest.filter { it.kind != FULL } + rest.filter { it.kind == FULL }
    }

    @Synchronized fun next(ctx: Context): Req? {
        val l = load(ctx).filter { it.fail.isEmpty() }
        return l.firstOrNull { it.kind != FULL } ?: l.firstOrNull()
    }

    @Synchronized fun urgent(ctx: Context) = load(ctx).any { it.fail.isEmpty() && it.kind != FULL }

    @Synchronized fun remove(ctx: Context, qid: Long) {
        if (current == qid) cancelQid = qid
        load(ctx).removeAll { it.qid == qid }
        save(ctx)
    }

    fun removeId(ctx: Context, kind: String, id: Long) =
        list(ctx).filter { it.kind == kind && it.id == id }.forEach { remove(ctx, it.qid) }

    @Synchronized fun clear(ctx: Context) {
        cancelQid = current
        load(ctx).filter { it.kind == FULL }.forEach { r -> Sched.update(ctx, r.id) { x -> x.bfPage = 0; x.bfText = "전부 받기 멈춤" } }
        load(ctx).clear()
        save(ctx)
    }

    @Synchronized fun failed(ctx: Context, r: Req, why: String) { r.fail = why; save(ctx) }

    /** '목록 전부 받기' 중에 못 받은 작품을 실패 목록에 적어 둠 (나중에 다시 받기) */
    @Synchronized fun addFailed(ctx: Context, id: Long, post: String, folder: String, why: String, got: Int) {
        lastQid = maxOf(lastQid + 1, System.currentTimeMillis())
        val r = Req(lastQid, ONE, id, post, folder, fail = why, got = got)
        val l = load(ctx)
        l.removeAll { it.same(r) && it.fail.isNotEmpty() }
        if (l.none { it.same(r) }) l.add(r)
        save(ctx)
    }

    fun retry(ctx: Context, r: Req) {
        synchronized(this) { r.fail = ""; r.cur = ""; r.tries = 0; save(ctx) }
        kick(ctx)
    }

    /** 이 글을 시작한다고 적어 둠. 같은 글에서 앱이 3번 꺼졌으면 false → 건너뜀 (계속 꺼지기만 하지 않게) */
    @Synchronized fun begin(ctx: Context, r: Req, post: String): Boolean {
        if (r.cur == post) r.tries++ else { r.cur = post; r.tries = 1 }
        save(ctx)
        return r.tries <= 3
    }

    /** 정상적으로 끝났거나 정상적으로 멈춤 → 꺼진 횟수로 세지 않음 */
    @Synchronized fun end(ctx: Context, r: Req) { r.cur = ""; r.tries = 0; save(ctx) }

    fun check() { if (workerStopped() || cancelQid == current && current != 0L) throw Stopped() }

    /** 기다리되 멈추라면 바로 멈춤 */
    fun sleep(ms: Long) { val t = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < t) { check(); Thread.sleep(300) } }

    /** 일꾼 깨우기 (이미 돌고 있으면 그대로 둠: 일꾼은 언제나 하나) */
    fun kick(ctx: Context) {
        val app = ctx.applicationContext
        start(app)
        // 일꾼이 막 끝나는 순간에 넣은 것도 놓치지 않게
        main.postDelayed({ if (current == 0L && waiting(app) > 0) start(app) }, 4000)
    }

    private fun start(app: Context) {
        val req = OneTimeWorkRequestBuilder<QueueWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(app).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, req)
    }

    /** 알림 글자만 바꿈 (서비스를 다시 시작시키지 않음). 1초에 한 번까지만 */
    private var lastNote = 0L
    fun note(ctx: Context, title: String, text: String, force: Boolean = false) {
        nowText = text.replace("\n", " · ")
        val now = System.currentTimeMillis()
        if (!force && now - lastNote < 1000) return
        lastNote = now
        val left = (waiting(ctx) - 1).coerceAtLeast(0)
        try {
            ctx.getSystemService(NotificationManager::class.java)
                .notify(NOTE, Sched.working(ctx, text + (if (left > 0) "\n대기 ${left}개" else ""), title))
        } catch (e: Exception) {}
    }

    /** 일꾼 본체 */
    fun run(ctx: Context, stopped: () -> Boolean) {
        workerStopped = stopped
        // 지난번에 꺼지면서 남은 임시 그림 치우기 (지금은 이 일꾼만 쓰는 폴더)
        File(ctx.cacheDir, "schedzip").deleteRecursively()
        val wl = ctx.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lightbrowser:queue").apply { setReferenceCounted(false) }
        try {
            while (!stopped()) {
                val r = synchronized(this) { next(ctx)?.also { cancelQid = 0; current = it.qid } } ?: break
                nowText = "여는 중…"
                wl.acquire(3 * 60 * 60 * 1000L)
                try {
                    val finished = Sched.runReq(ctx, r)
                    if (finished) synchronized(this) { load(ctx).remove(r); save(ctx) }
                } catch (e: Stopped) {
                    end(ctx, r)      // 지운 것이면 이미 목록에 없음, 시스템이 멈춘 것이면 남아서 이어짐
                } catch (e: Throwable) {
                    failed(ctx, r, if (e is OutOfMemoryError) "메모리 부족" else (e.message ?: e.javaClass.simpleName))
                } finally {
                    Sched.progress = null
                    synchronized(this) { current = 0; nowText = "" }
                }
            }
        } finally {
            runCatching { wl.release() }
        }
    }
}

/** 대기열을 하나씩 처리하는 하나뿐인 일꾼 */
class QueueWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        Diag.install(ctx)
        // 앞 일꾼이 아직 정리 중이면 기다림 (둘이 겹쳐 돌지 않게)
        if (!Queue.lock.tryLock(150, TimeUnit.SECONDS)) return Result.retry()
        try {
            try {
                val n = Sched.working(ctx, "준비 중…", "받기")
                // 안드로이드 14+: dataSync는 하루 6시간이 지나면 시스템이 앱을 강제로 끄므로 제한 없는 종류로
                val info = when {
                    Build.VERSION.SDK_INT >= 34 -> ForegroundInfo(Queue.NOTE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    Build.VERSION.SDK_INT >= 29 -> ForegroundInfo(Queue.NOTE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    else -> ForegroundInfo(Queue.NOTE, n)
                }
                setForegroundAsync(info).get()
            } catch (e: Exception) {}
            Queue.run(ctx) { isStopped }
        } finally {
            Queue.lock.unlock()
            ctx.getSystemService(NotificationManager::class.java).cancel(Queue.NOTE)
        }
        return Result.success()
    }
}
