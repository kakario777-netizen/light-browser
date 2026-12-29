package com.kakario.lightbrowser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 예약 저장: 정해 둔 페이지를 정해 둔 때마다 몰래 열어서, 안에 있는 그림 중 아직 안 받은 것만 저장.
 * 화면이 꺼져 있어도 돈다 (생방 녹화 예약처럼). 저장 위치: 다운로드/라이트 브라우저/<이름>/
 */
object Sched {

    class Item(
        val id: Long,
        var url: String,
        var name: String,
        var everyMin: Int,          // 몇 분마다 (0이면 매일 정해진 시각)
        var atHour: Int = 9,
        var atMin: Int = 0,
        var minPx: Int = 300,       // 이보다 작은 그림(아이콘·광고)은 안 받음
        var enabled: Boolean = true,
        var lastRun: Long = 0,
        var lastResult: String = "",
        var total: Int = 0,
        var nextAt: Long = 0,
        var mode: Int = 0,          // 0: 이 페이지 그림, 1: 목록에 새 글이 올라오면 그 글의 그림
        var patterns: List<String> = emptyList(),   // 새 글 링크 모양 (mode 1)
        var times: List<Int> = emptyList(),         // 매일 확인할 시각들 (분 단위, everyMin == 0일 때)
        var ftp: Boolean = false,                   // FTP로도 올리기
        var bfPage: Int = 0,                        // 처음부터 전부 받기: 지금 받는 쪽 (0이면 안 함)
        var bfMax: Int = 0,
        var bfTpl: String = "",                     // 쪽 주소 틀 ({N} 자리에 쪽 번호)
        var bfText: String = "",
        var zip: Boolean = true,                    // 글마다 압축(zip) 하나로 저장·올리기
        var full: Boolean = false,                  // 예약이 아니라 '목록 전부 받기' 한 번짜리
    ) {
        fun toJson() = JSONObject().put("id", id).put("url", url).put("name", name).put("every", everyMin)
            .put("h", atHour).put("m", atMin).put("min", minPx).put("on", enabled).put("last", lastRun)
            .put("res", lastResult).put("total", total).put("next", nextAt).put("mode", mode)
            .put("pat", JSONArray(patterns)).put("times", JSONArray(times)).put("ftp", ftp)
            .put("bfp", bfPage).put("bfm", bfMax).put("bft", bfTpl).put("bfx", bfText).put("zip", zip).put("full", full)

        fun whenText(): String = when {
            everyMin == 0 -> "매일 " + dayTimes().joinToString(", ") { "%02d:%02d".format(it / 60, it % 60) }
            everyMin % 1440 == 0 -> "${everyMin / 1440}일마다"
            everyMin % 60 == 0 -> "${everyMin / 60}시간마다"
            else -> "${everyMin}분마다"
        }

        fun dayTimes(): List<Int> = times.ifEmpty { listOf(atHour * 60 + atMin) }.sorted()

        companion object {
            fun of(o: JSONObject) = Item(o.getLong("id"), o.getString("url"), o.optString("name"), o.optInt("every", 180),
                o.optInt("h", 9), o.optInt("m", 0), o.optInt("min", 300), o.optBoolean("on", true), o.optLong("last"),
                o.optString("res"), o.optInt("total"), o.optLong("next"), o.optInt("mode"),
                o.optJSONArray("pat")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList(),
                o.optJSONArray("times")?.let { a -> List(a.length()) { a.getInt(it) } } ?: emptyList(),
                o.optBoolean("ftp"), o.optInt("bfp"), o.optInt("bfm"), o.optString("bft"), o.optString("bfx"), o.optBoolean("zip", true), o.optBoolean("full"))
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("sched", Context.MODE_PRIVATE)

    /** 테스트할 때만: 한 단계씩 무슨 일이 있었는지 기록 */
    @Volatile var report: StringBuilder? = null

    /** 받는 중 알림에 보여줄 것: (작품 이름, 이 작품에서 받은 장수) — 일하는 쪽에서 설정 */
    @Volatile var progress: ((String, Int) -> Unit)? = null
    private fun rlog(s: String) {
        report?.append(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date()))?.append("  ")?.append(s)?.append('\n')
    }
    fun lastTest(ctx: Context): String = prefs(ctx).getString("lastTest", "") ?: ""
    fun setLastTest(ctx: Context, s: String) = prefs(ctx).edit().putString("lastTest", s).apply()

    fun list(ctx: Context): MutableList<Item> = try {
        val a = JSONArray(prefs(ctx).getString("items", "[]"))
        MutableList(a.length()) { Item.of(a.getJSONObject(it)) }
    } catch (e: Exception) { mutableListOf() }

    @Synchronized
    fun saveAll(ctx: Context, items: List<Item>) {
        prefs(ctx).edit().putString("items", JSONArray(items.map { it.toJson() }).toString()).apply()
    }

    @Synchronized
    fun update(ctx: Context, id: Long, f: (Item) -> Unit) {
        val l = list(ctx)
        l.firstOrNull { it.id == id }?.let(f)
        saveAll(ctx, l)
    }

    @Synchronized
    fun add(ctx: Context, it: Item, runNow: Boolean) {
        val l = list(ctx)
        l.add(it)
        saveAll(ctx, l)
        plan(ctx, it, if (runNow) 5_000L else null)
    }

    fun remove(ctx: Context, id: Long) {
        synchronized(this) { saveAll(ctx, list(ctx).filter { it.id != id }) }
        Queue.removeId(ctx, Queue.FULL, id)
        Queue.removeId(ctx, Queue.SCHED, id)
        WorkManager.getInstance(ctx).cancelUniqueWork("sched-$id")
        File(ctx.filesDir, "sched/$id.json").delete()
        File(ctx.filesDir, "sched/$id.links").delete()
    }

    /** 다음 실행 예약 (delay를 주면 그만큼 뒤에, 아니면 주기·시각대로) */
    fun plan(ctx: Context, it: Item, delay: Long? = null) {
        val wm = WorkManager.getInstance(ctx)
        if (!it.enabled) {
            wm.cancelUniqueWork("sched-${it.id}")
            update(ctx, it.id) { x -> x.nextAt = 0 }
            return
        }
        val now = System.currentTimeMillis()
        val at = delay?.let { now + it } ?: nextTime(it, now)
        update(ctx, it.id) { x -> x.nextAt = at }
        val req = OneTimeWorkRequestBuilder<SchedWorker>()
            .setInitialDelay((at - now).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf("id" to it.id))
            .build()
        wm.enqueueUniqueWork("sched-${it.id}", ExistingWorkPolicy.REPLACE, req)
    }

    private fun nextTime(it: Item, now: Long): Long {
        if (it.everyMin > 0) return now + it.everyMin * 60_000L
        // 정해 둔 시각들 중 가장 가까운 다음 시각
        return it.dayTimes().map { t ->
            val c = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, t / 60); set(Calendar.MINUTE, t % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            if (c.timeInMillis <= now + 60_000) c.add(Calendar.DAY_OF_MONTH, 1)
            c.timeInMillis
        }.min()
    }

    /** 앱을 켤 때: 예약이 빠져 있으면 다시 걸어 둠 (폰을 껐다 켠 경우 등) */
    fun ensure(ctx: Context) {
        val now = System.currentTimeMillis()
        list(ctx).filter { it.enabled && !it.full }.forEach { if (it.nextAt < now - 60_000) plan(ctx, it, 10_000L) }
        // 받다가 앱이 꺼졌으면 남은 대기열을 이어서
        list(ctx).filter { it.bfPage != 0 }.forEach { x -> if (Queue.list(ctx).none { q -> q.kind == Queue.FULL && q.id == x.id }) Queue.add(ctx, Queue.FULL, x.id) }
        if (Queue.waiting(ctx) > 0) Queue.kick(ctx)
    }

    // ---------------- 실제 실행 ----------------

    private val main = Handler(Looper.getMainLooper())

    /** 페이지를 화면 없이 열어서 그림 주소들을 모음 (주소 → 그림 너비, 모르면 -1) */
    fun collect(ctx: Context, url: String, onlyPost: Boolean = false): Pair<Map<String, Int>, String> {
        lastReader = null   // 앞 작품의 뷰어 주소가 남아 있으면 안 됨
        val (res, title) = loadAndRun(ctx, url, if (onlyPost) POST_JS else COLLECT_JS, scroll = true)
        val m = LinkedHashMap<String, Int>()
        try {
            val o = JSONObject(res)
            lastReader = null
            o.keys().forEach { key ->
                when {
                    key == "__r" -> { lastReader = o.optString(key); rlog("그림 뷰어 링크: $lastReader") }
                    key.startsWith("__") -> rlog("페이지 분석: ${o.optString(key)}")
                    else -> m[key] = o.optInt(key, -1)
                }
            }
        } catch (e: Exception) {
            rlog("페이지 분석 결과를 못 읽음: ${res.take(200)}")
        }
        rlog("페이지 제목: ${title.ifBlank { "(없음)" }} · 고른 그림 주소 ${m.size}개")
        return m to title
    }

    @Volatile private var lastReader: String? = null

    /** 화면 없는 탭 하나를 열어 두고, 일하는 스레드에서 차례로 시키기 */
    class Headless(private val ctx: Context) {
        @Volatile private var wv: WebView? = null
        /** 페이지 엔진이 죽었는지 */
        @Volatile var dead = false
            private set

        fun open(url: String): Boolean {
            val done = CountDownLatch(1)
            var ok = false
            dead = false
            main.post {
                val w = WebView(ctx.applicationContext)
                w.settings.javaScriptEnabled = true
                w.settings.domStorageEnabled = true
                w.settings.offscreenPreRaster = true
                CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
                val dw = ctx.resources.displayMetrics.widthPixels
                val dh = ctx.resources.displayMetrics.heightPixels
                w.measure(View.MeasureSpec.makeMeasureSpec(dw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(dh, View.MeasureSpec.EXACTLY))
                w.layout(0, 0, dw, dh)
                w.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    dead = true
                    engineDied = true
                    if (wv === view) wv = null
                    try { view.destroy() } catch (e: Exception) {}
                    done.countDown()
                    return true   // 화면 없는 탭이 죽어도 앱은 그대로
                }
                    override fun onPageFinished(view: WebView, u: String) { ok = true; done.countDown() }
                }
                wv = w
                w.loadUrl(url)
            }
            done.await(40, TimeUnit.SECONDS)
            return ok
        }

        /** JS 결과(문자열) */
        fun eval(js: String): String {
            val done = CountDownLatch(1)
            var out = ""
            main.post {
                val w = wv ?: run { done.countDown(); return@post }
                w.evaluateJavascript(js) { r ->
                    out = try { (JSONTokener(r).nextValue() ?: "").toString() } catch (e: Exception) { r ?: "" }
                    done.countDown()
                }
            }
            done.await(10, TimeUnit.SECONDS)
            return out
        }

        fun close() = main.post { wv?.stopLoading(); wv?.destroy(); wv = null }
    }

    /** 이번 글을 받는 동안 페이지 엔진이 죽었는지 (죽었으면 그 글을 다시) */
    @Volatile private var engineDied = false

    private const val COUNT_JS = "(function(){try{if(typeof galleryinfo!='undefined'&&galleryinfo.files)return ''+galleryinfo.files.length}catch(e){}" +
        "var s=document.querySelector('select');if(s&&s.options.length>1)return ''+s.options.length;return '0'})()"

    /** 화면에 가장 크게 보이는 그림: '주소|다 떴는지' */
    private const val MAIN_IMG_JS = "(function(){var W=innerWidth,H=innerHeight,b=null,ba=0;document.querySelectorAll('img').forEach(function(e){" +
        "var r=e.getBoundingClientRect();var w=Math.min(r.right,W)-Math.max(r.left,0),h=Math.min(r.bottom,H)-Math.max(r.top,0);" +
        "if(w>0&&h>0&&w*h>ba){ba=w*h;b=e}});if(!b)return '';return (b.currentSrc||b.src)+'|'+(b.complete?b.naturalWidth:0)})()"

    /**
     * 그림 뷰어(한 장씩 보는 페이지): 주소 끝 번호(#1, #2 …)만 바꿔 가며 한 장씩 그림 주소를 모음.
     * 화면을 누르지 않아서 화면이 꺼져 있어도 됨.
     */
    fun readerImages(ctx: Context, readerUrl: String): List<String> {
        val h = Headless(ctx)
        val out = LinkedHashSet<String>()
        try {
            val base = readerUrl.substringBefore('#')
            if (!h.open("$base#1")) { rlog("그림 뷰어를 못 열었어요: $base"); return emptyList() }
            Thread.sleep(2500)
            val count = h.eval(COUNT_JS).toIntOrNull() ?: 0
            rlog("그림 뷰어 열림: $base · 장 수 ${if (count > 0) "${count}장" else "모름 (같은 그림이 계속 나오면 멈춤)"}")
            var prev = ""
            var miss = 0
            for (n in 1..(if (count > 0) count else 3000)) {
                var src = ""
                for (attempt in 0 until 3) {
                    Queue.check()
                    if (h.dead || (attempt == 0 && n % 150 == 0)) {
                        // 한 페이지에 그림이 계속 쌓이지 않게 가끔 새로 엶 (엔진이 죽었을 때도)
                        val died = h.dead
                        h.close()
                        if (died) Queue.sleep(2000)
                        if (!h.open("$base#$n")) rlog("그림 뷰어를 다시 못 열었어요 (${n}장째)")
                        Thread.sleep(2500)
                    } else if (n > 1) h.eval("location.hash='#$n';'1'")
                    val t0 = System.currentTimeMillis()
                    while (System.currentTimeMillis() - t0 < 6000 && !h.dead) {
                        Thread.sleep(250)
                        val r = h.eval(MAIN_IMG_JS)
                        val s = r.substringBeforeLast('|')
                        val nw = r.substringAfterLast('|').toIntOrNull() ?: 0
                        // 다 뜬 '진짜' 그림만: 로딩 중 그림(작은 빈 그림)이나 이미 모은 앞 장은 기다림
                        if (s.startsWith("http") && s != prev && s !in out && nw >= 300) { src = s; break }
                    }
                    if (src.isNotEmpty() || !h.dead) break   // 엔진이 죽었을 때만 같은 장을 다시
                }
                if (src.isEmpty()) {
                    miss++
                    rlog("${n}번째 장 그림이 안 바뀜 (${miss}번 연속)")
                    if (miss >= 3 && (count == 0 || n >= count)) break
                    if (miss >= 8) break
                    continue
                }
                miss = 0
                prev = src
                out.add(src)
                if (n % 50 == 0) rlog("그림 뷰어 ${n}장째까지 주소 모음")
            }
            rlog("그림 뷰어에서 주소 ${out.size}개 모음")
        } catch (e: Exception) {
            rlog("그림 뷰어 오류: ${e.message}")
        } finally {
            h.close()
        }
        return out.toList()
    }

    /** 페이지를 화면 없이 열고(새 탭처럼) JS를 돌린 결과와 제목. 끝나면 그 '탭'은 닫음 */
    fun loadAndRun(ctx: Context, url: String, js: String, scroll: Boolean): Pair<String, String> {
        Queue.check()
        val done = CountDownLatch(1)
        var gone = false
        var result = ""
        var title = ""
        var made: WebView? = null
        main.post {
            val wv = WebView(ctx.applicationContext)
            made = wv
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.settings.loadsImagesAutomatically = true
            wv.settings.offscreenPreRaster = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
            // 화면에 붙이지 않고 폰 화면 크기로 그려지게
            val w = ctx.resources.displayMetrics.widthPixels
            val h = ctx.resources.displayMetrics.heightPixels
            wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            wv.layout(0, 0, w, h)
            var started = false
            fun finish() {
                if (started || gone) return
                started = true
                // 아래로 조금씩 내리며 늦게 뜨는 그림까지 불러옴
                var k = 0
                val steps = 14
                val scroller = object : Runnable {
                    override fun run() {
                        if (gone) return
                        if (scroll && k <= steps) {
                            wv.evaluateJavascript("window.scrollTo(0,(document.body?document.body.scrollHeight:0)*$k/$steps)", null)
                            k++
                            main.postDelayed(this, 700)
                            return
                        }
                        wv.evaluateJavascript(js) { res ->
                            result = try { JSONTokener(res).nextValue() as? String ?: "" } catch (e: Exception) { "" }
                            title = wv.title ?: ""
                            wv.stopLoading()
                            wv.destroy()
                            done.countDown()
                        }
                    }
                }
                main.postDelayed(scroller, if (scroll) 2500 else 4500)
            }
            wv.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    gone = true
                    engineDied = true
                    made = null
                    rlog("페이지 엔진이 죽음 · 다시 시도")
                    try { view.destroy() } catch (e: Exception) {}
                    done.countDown()
                    return true   // 화면 없는 탭이 죽어도 앱은 그대로
                }
                override fun onPageFinished(view: WebView, u: String) { rlog("페이지 열림: $u"); finish() }
                override fun onReceivedError(view: WebView, req: android.webkit.WebResourceRequest, err: android.webkit.WebResourceError) {
                    if (req.isForMainFrame) rlog("페이지 열기 오류: ${err.errorCode} ${err.description}")
                }
                override fun onReceivedHttpError(view: WebView, req: android.webkit.WebResourceRequest, r: android.webkit.WebResourceResponse) {
                    if (req.isForMainFrame) rlog("페이지 서버 응답: ${r.statusCode} ${r.reasonPhrase}")
                }
            }
            rlog("화면 없이 열기: $url (크기 ${w}x${h})")
            wv.loadUrl(url)
            // 페이지가 끝까지 안 떠도 40초 뒤에는 있는 만큼 모음
            main.postDelayed({ if (!started) rlog("40초 동안 다 안 떠서 있는 만큼 모음"); finish() }, 40_000)
        }
        val ok = done.await(120, TimeUnit.SECONDS)
        // 시간 안에 안 끝났으면 그 화면 없는 탭을 확실히 닫음 (안 닫으면 받을수록 메모리가 쌓여 튕김)
        if (!ok) main.post { gone = true; made?.let { w -> try { w.stopLoading(); w.destroy() } catch (e: Exception) {} } }
        return result to title
    }

    private const val COLLECT_JS = "(function(){var out={};" +
        "function add(u,w){if(!u||u.indexOf('data:')==0||u.indexOf('blob:')==0)return;try{u=new URL(u,location.href).href}catch(e){return}" +
        "if(!(u in out)||out[u]<w)out[u]=w;}" +
        "document.querySelectorAll('img').forEach(function(e){var w=e.naturalWidth||-1;add(e.currentSrc||e.src,w);" +
        "['data-src','data-original','data-lazy-src','data-url','data-full','data-zoom-image'].forEach(function(a){var v=e.getAttribute(a);if(v)add(v,-1)});" +
        "var ss=e.getAttribute('srcset')||e.getAttribute('data-srcset');if(ss){var best=null,bw=0;ss.split(',').forEach(function(p){var t=p.trim().split(/\\s+/);" +
        "var n=parseInt(t[1])||1;if(n>=bw){bw=n;best=t[0]}});add(best,-1)}});" +
        "document.querySelectorAll('a[href]').forEach(function(a){if(/\\.(jpe?g|png|webp|gif|avif)(\\?|$)/i.test(a.href))add(a.href,-1)});" +
        "return JSON.stringify(out);})()"

    // ---------------- 목록에 새 글 ----------------

    /** 페이지 안 링크들 (주소 → 글자) */
    const val LINKS_JS = "(function(){var o=[];document.querySelectorAll('a[href]').forEach(function(a){" +
        "var raw=a.href;if(!/^https?:/.test(raw))return;var h=raw.split('#')[0];o.push([h,(a.innerText||'').trim().slice(0,80),raw]);});" +
        "return JSON.stringify(o);})()"

    fun parseLinks(res: String?): List<String> = try {
        val a = JSONArray(res ?: "[]")
        List(a.length()) { a.getJSONArray(it).getString(0) }.distinct()
    } catch (e: Exception) { emptyList() }

    /** '#' 뒤까지 그대로 (쪽 번호가 #2, #3 … 으로 붙는 사이트용) */
    fun parseRaw(res: String?): List<String> = try {
        val a = JSONArray(res ?: "[]")
        List(a.length()) { a.getJSONArray(it).let { x -> x.optString(2, x.getString(0)) } }.distinct()
    } catch (e: Exception) { emptyList() }

    /** 글자가 숫자 하나뿐인 링크들 (목록 아래 '2' '3' 같은 쪽 번호). 주소에도 그 숫자가 들어 있는 것만 */
    fun parseNumbered(res: String?): Set<String> = try {
        val a = JSONArray(res ?: "[]")
        (0 until a.length()).map { a.getJSONArray(it) }.filter { x ->
            val t = x.optString(1).trim('[', ']', ' ')
            t.length in 1..5 && t.all { c -> c.isDigit() } && Regex("(^|\\D)$t(\\D|$)").containsMatchIn(x.optString(2, x.getString(0)))
        }.map { it.optString(2, it.getString(0)) }.toSet()
    } catch (e: Exception) { emptySet() }

    /** 링크 모양: 같은 사이트·같은 경로에 번호만 다른 것끼리 같은 모양 (글 목록의 글 링크를 가려내려고) */
    fun shape(u: String): String {
        val p = Uri.parse(u)
        // 글 주소에 제목이 섞인 경우(제목-1234567.html)도 같은 모양으로: 긴 번호가 든 칸은 통째로 '*#'
        val path = (p.pathSegments ?: emptyList()).joinToString("/", prefix = "/") { seg ->
            if (Regex("\\d{3,}").containsMatchIn(seg)) "*#" + (seg.substringAfterLast('.', "").let { e -> if (e.length in 2..5 && !e.any { it.isDigit() }) ".$e" else "" })
            else seg.replace(Regex("\\d+"), "#")
        }
        val q = p.queryParameterNames.sorted().joinToString("&") { k ->
            val v = p.getQueryParameter(k) ?: ""
            k + "=" + (if (v.any { it.isDigit() }) v.replace(Regex("\\d+"), "#") else v)
        }
        return (p.host ?: "") + path + if (q.isNotEmpty()) "?$q" else ""
    }

    /** 글 링크로 보이는 모양들: 번호가 들어 있고 5개 이상 반복되는 모양 */
    fun postShapes(listUrl: String, links: List<String>): List<String> {
        val host = Uri.parse(listUrl).host
        val count = links.filter { Uri.parse(it).host == host }.groupingBy { shape(it) }.eachCount()
        val good = count.filter { (k, n) -> n >= 3 && k.contains('#') }.keys
        return good.sortedByDescending { count[it] }.take(5)
    }

    /**
     * 목록 아래 쪽 번호(1 2 3 … 끝)에서 '쪽 주소 틀'과 마지막 쪽 번호를 알아냄.
     * 목록 주소와 숫자 하나(쪽 번호)만 다른 링크들을 찾음: ?page=3 또는 /page/3 같은 것
     */
    fun pageTemplate(listUrl: String, res: String?): Pair<String, Int>? {
        val links = parseRaw(res)
        val numbered = parseNumbered(res)
        // 주소 끝 #2, #3 … 으로 쪽이 바뀌는 사이트
        val listBase = listUrl.substringBefore('#')
        val hashPages = links.mapNotNull { l -> if (l.substringBefore('#') == listBase) l.substringAfter('#', "").toIntOrNull() else null }
        if (hashPages.size >= 2 || hashPages.isNotEmpty() && links.any { it in numbered && it.substringBefore('#') == listBase }) return "$listBase#{N}" to hashPages.max()
        val lp = Uri.parse(listBase)
        val byKey = HashMap<String, MutableList<Pair<String, Int>>>()
        val sure = HashSet<String>()   // 글자가 쪽 번호인 링크가 든 묶음
        for (l in links) {
            val p = Uri.parse(l.substringBefore('#'))
            if (p.host != lp.host) continue
            if (p.path == lp.path) {
                // 쿼리에서 숫자 하나만 다름
                val keys = p.queryParameterNames + lp.queryParameterNames
                val diff = keys.filter { k -> p.getQueryParameter(k) != lp.getQueryParameter(k) }
                if (diff.size != 1) continue
                val k = diff[0]
                val v = p.getQueryParameter(k)?.toIntOrNull() ?: continue
                val tpl = lp.buildUpon().clearQuery().apply {
                    (lp.queryParameterNames + k).forEach { q -> appendQueryParameter(q, if (q == k) "{N}" else lp.getQueryParameter(q)) }
                }.build().toString().replace("%7BN%7D", "{N}")
                byKey.getOrPut("q:$k") { mutableListOf() }.add(tpl to v)
                if (l in numbered) sure.add("q:$k")
            } else {
                // 경로에서 숫자 한 칸만 다름 (/list/3, /page/3)
                val a = lp.pathSegments
                val b = p.pathSegments
                val idx: Int
                if (b.size == a.size) {
                    val d = a.indices.filter { i -> a[i] != b[i] }
                    if (d.size != 1 || b[d[0]].toIntOrNull() == null) continue
                    idx = d[0]
                } else if (b.size == a.size + 2 && b.take(a.size) == a && b.last().toIntOrNull() != null) {
                    idx = b.size - 1
                } else continue
                if (p.query != lp.query) continue
                val segs = b.toMutableList().also { s2 -> s2[idx] = "{N}" }
                val tpl = p.buildUpon().path("/" + segs.joinToString("/")).build().toString().replace("%7BN%7D", "{N}")
                byKey.getOrPut("p:$tpl") { mutableListOf() }.add(tpl to b[idx].toInt())
                if (l in numbered) sure.add("p:$tpl")
            }
        }
        // 쪽이 둘뿐이면 1쪽에는 '2' 링크 하나만 있음 → 글자가 번호면 하나라도 인정
        val best = (byKey.filterKeys { it in sure }.values.maxByOrNull { it.size }
            ?: byKey.values.filter { it.size >= 2 }.maxByOrNull { it.size }) ?: return null
        return best[0].first to best.maxOf { it.second }
    }

    /** 작품 하나 받기 (꾸욱 → '이 작품 받기'): 대기열에 넣기만 함. 앞에 남은 개수를 돌려줌 */
    fun one(ctx: Context, post: String, folder: String): Int = Queue.add(ctx, Queue.ONE, post = post, folder = folder)

    /** 테스트: 글 하나를 (화면 없이) 받아 봄 */
    fun test(ctx: Context, post: String, ftp: Boolean) { Queue.add(ctx, Queue.TEST, post = post, ftp = ftp) }

    /** 처음부터 전부 받기 시작: 마지막 쪽 맨 아래 글부터 1쪽 맨 위 글까지 */
    fun startBackfill(ctx: Context, id: Long) {
        update(ctx, id) { x -> if (x.bfPage <= 0) x.bfPage = -1; x.bfText = "차례 기다리는 중" }
        Queue.add(ctx, Queue.FULL, id)
    }

    fun stopBackfill(ctx: Context, id: Long) {
        Queue.removeId(ctx, Queue.FULL, id)
        update(ctx, id) { x -> x.bfPage = 0; x.bfText = "전부 받기 멈춤" }
    }

    fun seenFile(ctx: Context, id: Long) = File(ctx.filesDir, "sched/$id.links").apply { parentFile?.mkdirs() }

    /** 등록할 때: 지금 보이는 글들은 '이미 본 것'으로 */
    fun baseline(ctx: Context, id: Long, links: List<String>) {
        runCatching { seenFile(ctx, id).writeText(JSONArray(links).toString()) }
    }

    /** 목록을 열어 새 글을 찾고, 새 글마다 (새 탭처럼) 열어 그림을 다 받고 닫음 */
    private fun runPosts(ctx: Context, it: Item, up: Ftp.Session?): Pair<Int, String> {
        val (res, _) = loadAndRun(ctx, it.url, LINKS_JS, scroll = false)
        val links = parseLinks(res)
        if (links.isEmpty()) return 0 to "목록을 못 열었어요"
        val seen = LinkedHashSet<String>()
        try { JSONArray(seenFile(ctx, it.id).readText()).let { a -> for (i in 0 until a.length()) seen.add(a.getString(i)) } } catch (e: Exception) {}
        val shapes = it.patterns.toSet()
        val fresh = links.filter { l -> l !in seen && (shapes.isEmpty() || shape(l) in shapes) }.take(20)
        if (fresh.isEmpty()) return 0 to "새 글 없음"
        var pics = 0
        var posts = 0
        // 오래된 글(목록 아래쪽)부터
        for (post in fresh.reversed()) {
            val one = Item(it.id, post, it.name, 0, minPx = it.minPx)
            val (n, _) = saveImagesOf(ctx, one, folderOverride = "", up = up)
            seen.add(post)
            posts++
            pics += n.coerceAtLeast(0)
            runCatching { seenFile(ctx, it.id).writeText(JSONArray(seen.toList().takeLast(5000)).toString()) }
        }
        return pics to "새 글 ${posts}개 · 그림 ${pics}장 저장"
    }

    /** 글 하나 (처음부터 전부 받기에서 씀) */
    /** 방금 받은 작품에서 못 받은 장수 */
    @Volatile private var lastFailed = 0
    /** 다시 받기: 전에 이만큼 받아 둔 작품 (-1이면 처음 받는 것) */
    @Volatile private var replaceOver = -1

    fun savePost(ctx: Context, it: Item, post: String, up: Ftp.Session?, had: Int = -1): Int {
        replaceOver = had
        var n = 0
        try { for (t in 0 until 3) {
            engineDied = false
            n = saveImagesOf(ctx, Item(it.id, post, it.name, 0, minPx = it.minPx, zip = it.zip), folderOverride = "", up = up).first.coerceAtLeast(0)
            if (n > 0 || !engineDied) break
            Queue.sleep(3000)   // 페이지 엔진이 죽어서 못 받은 것 → 잠깐 쉬고 다시
        } } finally { replaceOver = -1 }
        return n
    }

    /**
     * 글 본문 그림만: 아래쪽 '다른 글' 미리보기·추천 글 썸네일은 빼기.
     * - 다른 페이지로 가는 링크 안에 든 그림은 뺌 (다른 글 썸네일은 그 글로 가는 링크)
     * - 화면 폭의 40%보다 좁게 그려진 그림은 뺌 (목록 썸네일·아이콘). 본문 그림은 거의 화면 폭 가득
     * - 본문 첫 그림이 든 영역(글 내용 칸) 밖에 있는 그림은 뺌
     */
    private const val POST_JS = "(function(){var out={},W=innerWidth,here=location.href.split('#')[0];" +
        "function add(u,w){if(!u||u.indexOf('data:')==0||u.indexOf('blob:')==0)return;try{u=new URL(u,location.href).href}catch(e){return}if(!(u in out)||out[u]<w)out[u]=w;}" +
        "function foreign(e){var a=e.closest('a[href]');if(!a)return false;var h=a.href.split('#')[0];" +
        "if(!/^https?:/.test(h)||h==here)return false;if(/\\.(jpe?g|png|webp|gif|avif)(\\?|$)/i.test(h))return false;return true;}" +
        "var imgs=[].slice.call(document.querySelectorAll('img')).filter(function(e){var r=e.getBoundingClientRect();return r.width>=W*0.4&&!foreign(e);});" +
        "var all=document.querySelectorAll('img').length,wide=[].slice.call(document.querySelectorAll('img')).filter(function(e){return e.getBoundingClientRect().width>=W*0.4}).length;" +
        "out['__d']='주소 '+location.href+' · 그림 태그 '+all+'개 · 화면 폭 40% 이상 '+wide+'개 · 다른 글 링크 아닌 큰 그림 '+imgs.length+'개 · canvas '+document.querySelectorAll('canvas').length+'개 · 화면 폭 '+W;" +
        // 그림 뷰어(리더)로 가는 링크: 큰 표지 그림이 가리키는 곳, 또는 /reader/ 링크
        "var rd=null;[].slice.call(document.querySelectorAll('img')).some(function(e){var r=e.getBoundingClientRect();var a=e.closest('a[href]');" +
        "if(r.width>=W*0.4&&a&&a.host==location.host&&a.href.split('#')[0]!=here){rd=a.href;return true}return false});" +
        "if(!rd){var ra=document.querySelector('a[href*=\"/reader/\"],a[href*=\"/viewer/\"]');if(ra)rd=ra.href;}" +
        "if(rd)out['__r']=rd;" +
        "if(!imgs.length)return JSON.stringify(out);" +
        // 본문 칸: 첫 큰 그림에서 위로 올라가며, 그 칸 안의 큰 그림 수가 가장 많아질 때까지 (다른 글 링크가 많이 든 칸은 넘지 않음)
        "var box=imgs[0],best=imgs[0],bestN=1;for(var p=imgs[0].parentElement;p&&p!=document.body;p=p.parentElement){" +
        "var n=imgs.filter(function(i){return p.contains(i)}).length;var links=[].slice.call(p.querySelectorAll('a[href] img')).filter(foreign).length;" +
        "if(links>=4)break;if(n>bestN){bestN=n;best=p;}}" +
        "imgs.forEach(function(e){if(best===e||best.contains(e)){var w=e.naturalWidth||-1;add(e.currentSrc||e.src,w);" +
        "['data-src','data-original','data-lazy-src','data-url'].forEach(function(a){var v=e.getAttribute(a);if(v)add(v,-1)});}});" +
        "out['__d']+=' · 본문 칸 안 그림 '+(Object.keys(out).length-1)+'개';" +
        "return JSON.stringify(out);})()"

    /** 한 번 실행: 새 그림만 받아 저장. 결과 문구를 돌려줌 */
    fun runOnce(ctx: Context, it: Item): Pair<Int, String> {
        val conf = Ftp.conf(ctx)
        val up = if (it.ftp && conf.ok) Ftp.Session(conf) else null
        try {
            val (n, text) = if (it.mode == 1) runPosts(ctx, it, up) else saveImagesOf(ctx, it, null, up)
            val ftpNote = when {
                it.ftp && !conf.ok -> " · FTP 서버 설정이 없어요"
                up?.error != null -> " · FTP 오류: ${up.error}"
                else -> ""
            }
            return n.coerceAtLeast(0) to text + ftpNote
        } finally {
            up?.close()
        }
    }

    /** 한 페이지를 열어 그 안의 그림을 받음. folderOverride가 있으면 '예약이름/글 제목' 폴더에 */
    private fun saveImagesOf(ctx: Context, it: Item, folderOverride: String?, up: Ftp.Session?): Pair<Int, String> {
        val perPost = folderOverride != null
        lastFailed = 0
        var (found, title) = if (perPost && it.url.contains("/reader/")) emptyMap<String, Int>() to "" else collect(ctx, it.url, onlyPost = perPost)
        // 글 페이지에 본문 그림이 없고 그림 뷰어로 가는 링크가 있으면 → 뷰어에서 한 장씩
        val reader = if (perPost && found.isEmpty()) (if (it.url.contains("/reader/")) it.url else lastReader) else null
        if (reader != null) {
            val list = readerImages(ctx, reader)
            found = LinkedHashMap<String, Int>().also { m -> list.forEach { u -> m[u] = -1 } }
            if (title.isBlank()) title = Uri.parse(it.url).lastPathSegment?.substringBeforeLast('.') ?: "글"
        }
        if (found.isEmpty()) return 0 to "그림을 못 찾음 (페이지가 안 열렸거나 그림이 없음)"
        val seenFile = File(ctx.filesDir, "sched/${it.id}.json").apply { parentFile?.mkdirs() }
        // 글마다 받을 때는 그 글 안에서만 중복을 봄 (다른 글의 같은 그림도 받음)
        val seen = LinkedHashSet<String>()
        val hashes = LinkedHashSet<String>()
        try {
            val o = JSONObject(seenFile.readText())
            o.optJSONArray("u")?.let { a -> for (i in 0 until a.length()) seen.add(a.getString(i)) }
            o.optJSONArray("h")?.let { a -> for (i in 0 until a.length()) hashes.add(a.getString(i)) }
        } catch (e: Exception) {
        }
        val ua = android.webkit.WebSettings.getDefaultUserAgent(ctx)
        var saved = 0
        var failed = 0
        val postName = niceTitle(title).ifBlank { clean(Uri.parse(it.url).lastPathSegment?.substringBeforeLast('.') ?: "글") }
        val folder = if (perPost) clean(it.name) + "/" + postName.take(120)
            else clean(it.name.ifBlank { title }.ifBlank { Uri.parse(it.url).host ?: "예약 저장" })
        if (perPost) { seen.clear(); hashes.clear() }
        // 글마다 압축: 그림은 임시 폴더에 모았다가 끝나면 zip 하나로 저장·올림
        val zipMode = perPost && it.zip
        val tmp = File(ctx.cacheDir, "schedzip/${it.id}_${System.nanoTime()}").apply { if (zipMode) mkdirs() }
        var idx = 0
        for ((u, w) in found) {
            Queue.check()
            idx++
            if (u in seen) { rlog("건너뜀 (이미 받음): $u"); continue }
            if (w in 1 until it.minPx) { seen.add(u); rlog("건너뜀 (작은 그림 ${w}px): $u"); continue }
            try {
                val c = URL(u).openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.setRequestProperty("User-Agent", ua)
                c.setRequestProperty("Referer", it.url)
                CookieManager.getInstance().getCookie(u)?.let { ck -> c.setRequestProperty("Cookie", ck) }
                if (c.responseCode != 200) { rlog("받기 실패 (서버 ${c.responseCode}): $u"); failed++; c.disconnect(); continue }
                val type = c.contentType ?: ""
                val bytes = c.inputStream.use { s -> s.readBytes() }
                c.disconnect()
                seen.add(u)
                if (!type.startsWith("image") && !Regex("\\.(jpe?g|png|webp|gif|avif)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
                    rlog("그림이 아님 ($type, ${bytes.size}B): $u"); continue
                }
                // 작은 그림(아이콘·버튼) 거르기
                val op = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, op)
                if (op.outWidth <= 0 && bytes.size < 20_000) { rlog("건너뜀 (그림으로 안 읽히는 작은 파일 ${bytes.size}B · 로딩 그림 같음): $u"); continue }
                if (op.outWidth > 0 && maxOf(op.outWidth, op.outHeight) < it.minPx) { rlog("건너뜀 (작은 그림 ${op.outWidth}x${op.outHeight}): $u"); continue }
                val h = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { b -> "%02x".format(b) }
                if (!hashes.add(h)) { rlog("건너뜀 (같은 그림): $u"); continue }   // 주소만 다른 같은 그림
                val ext = when {
                    type.contains("png") -> "png"; type.contains("webp") -> "webp"; type.contains("gif") -> "gif"
                    type.contains("avif") -> "avif"; else -> "jpg"
                }
                val base = clean(Uri.parse(u).lastPathSegment?.substringBeforeLast('.') ?: "img").take(60)
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.KOREA).format(java.util.Date())
                // 글마다 받을 때는 순서대로 번호 (0001, 0002 …) — 만화처럼 순서가 중요
                val fname = if (perPost) "%04d.%s".format(idx, ext) else "${stamp}_${base}.$ext"
                if (zipMode) {
                    File(tmp, fname).writeBytes(bytes)
                    saved++
                    progress?.invoke(postName, saved)
                    rlog("받음 ${bytes.size / 1024}KB ${op.outWidth}x${op.outHeight} → (압축할) $fname")
                    continue
                }
                if (saveImage(ctx, folder, fname, if (type.startsWith("image")) type else "image/$ext", bytes)) {
                    saved++; rlog("저장 ${bytes.size / 1024}KB ${op.outWidth}x${op.outHeight} → $folder/$fname")
                    progress?.invoke(postName, saved)
                } else { failed++; rlog("저장 실패: $fname") }
                up?.upload(folder, fname, bytes)
            } catch (e: Exception) {
                failed++
                rlog("받기 오류 ${e.javaClass.simpleName}: ${e.message} · $u")
            }
        }
        if (zipMode) {
            try {
                val files = tmp.listFiles()?.sortedBy { f -> f.name } ?: emptyList()
                if (files.isNotEmpty() && replaceOver > 0 && saved <= replaceOver) rlog("전보다 더 받지 못해서 전에 받은 압축을 그대로 둠")
                else if (files.isNotEmpty()) {
                    val zipName = postName.take(150) + ".zip"
                    val zf = File(tmp.parentFile, "${tmp.name}.zip")
                    java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(zf))).use { z ->
                        z.setLevel(1)   // 그림은 이미 압축돼 있어서 빠르게
                        files.forEach { f -> z.putNextEntry(java.util.zip.ZipEntry(f.name)); f.inputStream().use { s -> s.copyTo(z) }; z.closeEntry() }
                    }
                    val sub = clean(it.name)
                    if (saveFile(ctx, sub, zipName, "application/zip", zf, replace = replaceOver > 0)) rlog("압축 저장 ${zf.length() / 1024}KB (${files.size}장) → $sub/$zipName")
                    else { failed++; saved = 0; rlog("압축 저장 실패: $zipName") }
                    if (up != null) {
                        if (up.uploadFile(sub, zipName, zf)) rlog("FTP 올림 → $sub/$zipName") else rlog("FTP 올리기 실패: ${up.error}")
                    }
                    zf.delete()
                }
            } catch (e: Exception) {
                failed++
                saved = 0
                rlog("압축 오류: ${e.message}")
            } finally {
                tmp.deleteRecursively()
            }
        }
        lastFailed = failed
        // 기억은 최근 것 위주로 (파일이 끝없이 커지지 않게)
        if (!perPost) {
            val o = JSONObject().put("u", JSONArray(seen.toList().takeLast(20000))).put("h", JSONArray(hashes.toList().takeLast(20000)))
            runCatching { seenFile.writeText(o.toString()) }
        }
        val text = (if (saved > 0) "새 그림 ${saved}장 저장" else "새 그림 없음") + (if (failed > 0) " · 실패 $failed" else "")
        return saved to text
    }

    /**
     * 페이지 제목을 폴더·파일 이름으로 (이미지 모으기 때와 같은 규칙):
     * "제목 | 다른 제목 | 사이트" 처럼 나뉘어 있으면 한국어가 가장 많은 부분, 없으면 첫 부분. 자르지 않음.
     */
    fun niceTitle(raw: String?): String {
        val s = (raw ?: "").trim()
        if (s.isEmpty()) return ""
        val hangul = Regex("[가-힣]")
        val parts = s.split(Regex("\\s+[-–—|:·•]\\s+|\\s*[|｜]\\s*|\\s+::\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        val kor = parts.filter { hangul.containsMatchIn(it) }
        return clean((kor.maxByOrNull { p -> hangul.findAll(p).count() } ?: parts.firstOrNull() ?: s).trim())
    }

    /** 페이지 위 검색창에 들어 있는 검색어 (없으면 '') */
    const val SEARCH_JS = "(function(){var c=[].slice.call(document.querySelectorAll(" +
        "'input[type=search],input[name=q],input[name=query],input[name=keyword],input[name=search],input[name=stx],input[name=s],input[id*=query],input[id*=search],input[class*=search]'));" +
        "for(var i=0;i<c.length;i++){var v=(c[i].value||'').trim();if(v)return v;}" +
        "var t=[].slice.call(document.querySelectorAll('input[type=text],input:not([type])'));for(var j=0;j<t.length;j++){var r=t[j].getBoundingClientRect();" +
        "var v2=(t[j].value||'').trim();if(v2&&r.top<innerHeight*0.4)return v2;}return '';})()"

    /** 검색어를 주소에서라도 (search.html?검색어, ?q=검색어 …) */
    fun searchFromUrl(url: String): String {
        val p = Uri.parse(url.substringBefore('#'))
        listOf("q", "query", "keyword", "search", "stx", "s", "kw").forEach { k -> p.getQueryParameter(k)?.takeIf { it.isNotBlank() }?.let { return it } }
        val q = p.encodedQuery ?: return ""
        if (!q.contains('=')) return Uri.decode(q.replace("+", " "))
        return ""
    }

    /**
     * 메인 폴더 이름 후보 3~4개: 검색창 검색어(그리고 태그 뺀 핵심 단어), 목록에 공통으로 나오는 작가,
     * 글 제목들에 공통으로 들어간 단어, 페이지 제목
     */
    fun nameCandidates(search: String?, url: String, title: String?, linksRes: String?): List<String> {
        val out = LinkedHashSet<String>()
        val s = search?.trim().orEmpty().ifBlank { searchFromUrl(url) }
        if (s.isNotBlank()) {
            out.add(clean(s))
            // "artist:himajin_no_izu korean" → "himajin no izu" (태그 이름·언어 빼고 핵심 단어)
            val core = s.split(Regex("\\s+")).filter { w -> !Regex("^(korean|english|japanese|chinese|한국어|language:.*)$", RegexOption.IGNORE_CASE).matches(w) }
                .joinToString(" ") { w -> w.substringAfter(':').replace('_', ' ') }.trim()
            if (core.isNotBlank()) out.add(clean(core))
        }
        // 목록에 공통으로 나오는 작가 (작가 링크 글자 중 가장 많이 나온 것)
        val rows = try {
            val a = JSONArray(linksRes ?: "[]")
            List(a.length()) { a.getJSONArray(it).let { x -> x.getString(0) to x.optString(1) } }
        } catch (e: Exception) { emptyList() }
        rows.filter { (h, t) -> t.isNotBlank() && Regex("/(artist|artists|author|writer|circle|group|작가)[/=]|[?&](artist|author)=", RegexOption.IGNORE_CASE).containsMatchIn(h) }
            .groupingBy { it.second.trim() }.eachCount().filter { it.value >= 2 }.maxByOrNull { it.value }
            ?.let { out.add(clean(it.key)) }
        // 글 제목들에 공통으로 들어간 단어
        val shapes = postShapes(url, rows.map { it.first })
        val titles = rows.filter { (h, t) -> t.length > 2 && shape(h) in shapes }.map { it.second }.distinct()
        if (titles.size >= 3) {
            val stop = setOf("the", "of", "and", "a", "an", "to", "in", "on", "for", "with", "chap", "chapter", "vol", "ch", "part", "ep", "no", "by")
            val cnt = HashMap<String, Int>()
            titles.forEach { t ->
                t.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { w -> w.length >= 2 && w !in stop && !w.all { it.isDigit() } }.toSet()
                    .forEach { w -> cnt[w] = (cnt[w] ?: 0) + 1 }
            }
            cnt.filter { it.value >= maxOf(2, titles.size * 2 / 5) }.entries.sortedByDescending { it.value }.take(2)
                .map { it.key }.takeIf { it.isNotEmpty() }?.let { out.add(clean(it.joinToString(" "))) }
        }
        niceTitle(title).takeIf { it.isNotBlank() }?.let { out.add(it) }
        return out.filter { it.isNotBlank() && it != "img" }.take(4)
    }

    /** 메인 폴더 이름: 검색창 검색어 → 주소 속 검색어 → 페이지 제목 (한국어 위주) */
    fun mainName(search: String?, url: String, title: String?): String {
        val s = search?.trim().orEmpty().ifBlank { searchFromUrl(url) }
        return if (s.isNotBlank()) clean(s) else niceTitle(title)
    }

    private fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").replace(Regex("\\s+"), " ").trim().trimEnd('.').ifBlank { "img" }

    /** 큰 파일(zip)을 다운로드/라이트 브라우저/<폴더>/에 저장 */
    private fun saveFile(ctx: Context, folder: String, name: String, mime: String, f: File, replace: Boolean = false): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            // 새 파일이 다 저장된 뒤에 지울 옛 파일
            val old = if (!replace) emptyList() else ctx.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(name, Environment.DIRECTORY_DOWNLOADS + "/라이트 브라우저/" + folder + "/"), null)
                ?.use { c -> generateSequence { if (c.moveToNext()) c.getLong(0) else null }.toList() } ?: emptyList()
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/라이트 브라우저/" + folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
            ctx.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            old.forEach { id -> runCatching { ctx.contentResolver.delete(android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null) } }
            true
        } else {
            val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), folder).apply { mkdirs() }
            f.copyTo(File(dir, name), overwrite = true)
            true
        }
    } catch (e: Exception) { false }

    /**
     * 갤러리가 '다운로드/라이트 브라우저' 아래 그림을 앨범으로 잡지 않게 (.nomedia 하나).
     * 새 폴더 생길 때마다 갤러리가 '백업할까요?' 묻는 걸 막음. 한 번만 만들면 됨.
     */
    private fun ensureNoMedia(ctx: Context) {
        val p = prefs(ctx)
        if (p.getBoolean("nomedia", false) || Build.VERSION.SDK_INT < 29) return
        try {
            val rel = Environment.DIRECTORY_DOWNLOADS + "/라이트 브라우저/"
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, ".nomedia")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                ctx.contentResolver.openOutputStream(uri)?.use { }
                // 이름이 바뀌어 들어갔으면(.nomedia가 아니면) 소용없으니 지움
                val name = ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                if (name != ".nomedia") ctx.contentResolver.delete(uri, null, null)
                rlog(if (name == ".nomedia") "갤러리에 안 잡히게 .nomedia 만듦" else "갤러리 숨김 파일을 못 만듦 ($name)")
            }
        } catch (e: Exception) {
            rlog("갤러리 숨김 파일 오류: ${e.message}")
        }
        p.edit().putBoolean("nomedia", true).apply()
    }

    /** 다운로드/라이트 브라우저/<폴더>/에 저장 */
    private fun saveImage(ctx: Context, folder: String, name: String, mime: String, bytes: ByteArray): Boolean = try {
        ensureNoMedia(ctx)
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/라이트 브라우저/" + folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            true
        } else {
            val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), folder).apply { mkdirs() }
            File(dir, name).writeBytes(bytes)
            true
        }
    } catch (e: Exception) { false }

    // ---------------- 알림 ----------------

    private fun channel(ctx: Context) {
        val m = ctx.getSystemService(NotificationManager::class.java)
        if (m.getNotificationChannel("sched") == null) {
            m.createNotificationChannel(NotificationChannel("sched", "예약 저장", NotificationManager.IMPORTANCE_LOW))
        }
    }

    fun working(ctx: Context, name: String, title: String = "예약 저장 중"): Notification {
        channel(ctx)
        return Notification.Builder(ctx, "sched")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(name)
            .setStyle(Notification.BigTextStyle().bigText(name))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(ctx, 902, Intent(ctx, MainActivity::class.java).putExtra("open_queue", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
    }

    fun doneNote(ctx: Context, it: Item, text: String, test: Boolean = false) {
        channel(ctx)
        val open = PendingIntent.getActivity(ctx, if (test) 901 else 900, Intent(ctx, MainActivity::class.java)
            .putExtra(if (test) "open_test_log" else "open_sched", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        ctx.getSystemService(NotificationManager::class.java).notify(5000 + (it.id % 1000).toInt(),
            Notification.Builder(ctx, "sched")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("예약 저장 · ${it.name}")
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
    }

    // ---------------- 대기열에서 하나씩 ----------------

    private var oneDone = 0

    /** 대기열의 하나를 실행. 끝났으면 true (대기열에서 빠짐), 비켜 주거나 실패로 남기면 false */
    fun runReq(ctx: Context, r: Queue.Req): Boolean = when (r.kind) {
        Queue.ONE -> runOne(ctx, r)
        Queue.TEST -> runTest(ctx, r)
        Queue.SCHED -> runSched(ctx, r)
        Queue.FULL -> runFull(ctx, r)
        else -> true
    }

    private fun runOne(ctx: Context, r: Queue.Req): Boolean {
        val title = "작품 받기 · ${r.folder}"
        if (!Queue.begin(ctx, r, r.post)) { Queue.failed(ctx, r, "받다가 앱이 여러 번 꺼져서 건너뜀"); return false }
        Queue.note(ctx, title, "여는 중…", force = true)
        progress = { name, k -> Queue.note(ctx, title, "$name\n${k}장 받음") }
        val conf = Ftp.conf(ctx)
        // '목록 전부 받기'에서 실패한 작품이면 그 목록의 압축·FTP 설정을 따름
        val from = if (r.id != 0L) list(ctx).firstOrNull { x -> x.id == r.id } else null
        val up = if (conf.ok && from?.ftp != false) Ftp.Session(conf) else null
        val item = Item(2, r.post, r.folder, 0, zip = from?.zip != false)
        val had = if (r.got > 0) r.got else -1
        try {
            var n = savePost(ctx, item, r.post, up, had)
            if (n == 0) { Queue.sleep(5000); n = savePost(ctx, item, r.post, up, had) }
            if (n == 0) { Queue.failed(ctx, r, if (r.got > 0) "전에 ${r.got}장 받음 · 이번엔 못 받음" else "그림을 못 받음"); return false }
            if (lastFailed > 0) {
                val bad = lastFailed
                r.got = maxOf(r.got, n)
                Queue.failed(ctx, r, "${n}장 받음 · ${bad}장 빠짐")
                doneNote(ctx, Item(2000, r.post, r.folder, 0), "${bad}장이 빠진 작품이 있어요 · 받기 대기열에서 다시 받을 수 있어요")
                return false
            }
            oneDone++
            // 알림은 하나만 두고 고쳐 씀 (작품마다 쌓이지 않게)
            doneNote(ctx, Item(2000, r.post, r.folder, 0), "작품 ${oneDone}개 받음 · 방금 ${n}장" +
                (up?.let { u -> if (u.error == null) " · FTP에도 올림" else " · FTP 오류: ${u.error}" } ?: ""))
            return true
        } finally {
            up?.close()
        }
    }

    private fun runTest(ctx: Context, r: Queue.Req): Boolean {
        if (!Queue.begin(ctx, r, r.post)) return true
        Queue.note(ctx, "받기 테스트", "테스트 받는 중", force = true)
        progress = { p, k -> Queue.note(ctx, "받기 테스트", "$p\n이 작품 ${k}장") }
        val conf = Ftp.conf(ctx)
        val up = if (r.ftp && conf.ok) Ftp.Session(conf) else null
        val started = System.currentTimeMillis()
        val rep = StringBuilder()
        report = rep
        try {
            val pm = ctx.getSystemService(android.os.PowerManager::class.java)
            rep.append("테스트 시작 · 화면 ${if (pm.isInteractive) "켜짐" else "꺼짐"} · 배터리 최적화 ${if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) "빠짐" else "켜짐"}\n")
            val n = try { savePost(ctx, Item(1, r.post, "테스트", 0), r.post, up) } catch (e: Exception) {
                rep.append("오류: ${e.javaClass.simpleName} ${e.message}\n"); 0
            }
            rep.append("끝 · 화면 ${if (pm.isInteractive) "켜짐" else "꺼짐"} · 저장 ${n}장" + (up?.error?.let { " · FTP 오류: $it" } ?: "") + "\n")
            setLastTest(ctx, rep.toString())
            val secs = (System.currentTimeMillis() - started) / 1000
            val text = (if (n > 0) "그림 ${n}장 저장 (${secs}초)" else "그림을 못 받았어요 (${secs}초)") +
                (up?.error?.let { " · FTP 오류: $it" } ?: if (up != null) " · FTP에도 올림" else "")
            doneNote(ctx, Item(1, r.post, "테스트", 0), text, test = true)
        } finally {
            report = null
            up?.close()
        }
        return true
    }

    private fun runSched(ctx: Context, r: Queue.Req): Boolean {
        val it = list(ctx).firstOrNull { x -> x.id == r.id } ?: return true
        if (!it.enabled) return true
        if (Queue.begin(ctx, r, it.url)) {
            val title = "예약 저장 · ${it.name}"
            Queue.note(ctx, title, "확인 중…", force = true)
            progress = { post, n -> Queue.note(ctx, title, "$post\n이 작품 ${n}장") }
            val (n, text) = try { runOnce(ctx, it) } catch (e: Exception) { 0 to "실패: ${e.message ?: e.javaClass.simpleName}" }
            update(ctx, r.id) { x ->
                x.lastRun = System.currentTimeMillis()
                x.lastResult = text
                x.total += n
            }
            if (n > 0) doneNote(ctx, it, text)
        } else update(ctx, r.id) { x -> x.lastRun = System.currentTimeMillis(); x.lastResult = "받다가 앱이 여러 번 꺼져서 이번은 건너뜀" }
        list(ctx).firstOrNull { x -> x.id == r.id }?.let { x -> plan(ctx, x) }
        return true
    }

    /** 목록 페이지의 링크들. 안 열리면 잠깐 쉬었다가 몇 번 더 */
    private fun openList(ctx: Context, url: String, shapes: Set<String>): String {
        var last = ""
        for (t in 0 until 4) {
            if (t > 0) Queue.sleep(t * 10_000L)
            val (res, _) = loadAndRun(ctx, url, LINKS_JS, scroll = false)
            val l = parseLinks(res)
            if (l.isNotEmpty()) last = res
            // 메뉴만 먼저 뜨고 글 목록은 늦게 뜨는 사이트: 글이 보일 때까지 다시
            if (l.any { x -> shapes.isEmpty() || shape(x) in shapes }) return res
        }
        return last
    }

    /**
     * 처음부터 전부 받기: 마지막 쪽 → 1쪽, 쪽마다 맨 아래 글 → 맨 위 글 순서로.
     * 글 하나 받을 때마다 어디까지 했는지 저장해서, 끊겨도 그 다음부터 이어 받음.
     * 글 하나 끝날 때마다 먼저 할 것(작품 받기·예약)이 있으면 비켜 줌.
     */
    private fun runFull(ctx: Context, r: Queue.Req): Boolean {
        val id = r.id
        var it = list(ctx).firstOrNull { x -> x.id == id } ?: return true
        val title = "전부 받기 · ${it.name}"
        Queue.note(ctx, title, "목록 여는 중…", force = true)
        fun fail(why: String): Boolean {
            update(ctx, id) { x -> x.bfText = why }
            Queue.failed(ctx, r, why)
            return false
        }
        if (it.bfPage <= 0 || it.bfTpl.isEmpty()) {
            // 처음: 목록에서 쪽 주소 틀과 마지막 쪽 찾기
            var res = openList(ctx, it.url, it.patterns.toSet())
            if (res.isEmpty()) return fail("목록 페이지가 안 열려요")
            var found = pageTemplate(it.url, res)
            if (found == null) {
                // 쪽 번호가 늦게 떴을 수 있으니 한 번 더
                Queue.sleep(5000)
                res = openList(ctx, it.url, it.patterns.toSet())
                found = pageTemplate(it.url, res)
            }
            // 그래도 없으면 (한 쪽뿐인 목록이거나 번호가 링크가 아닌 사이트) 지금 이 쪽만이라도 받음
            val tpl = found ?: (it.url to 1)
            // 쪽 번호 줄에 끝 쪽이 다 안 보일 수 있어서, 마지막으로 보인 쪽을 열어 더 큰 번호가 있는지 몇 번 더 확인
            var max = tpl.second
            if (found != null) for (k in 0 until 8) {
                val (r2, _) = loadAndRun(ctx, tpl.first.replace("{N}", max.toString()), LINKS_JS, scroll = false)
                val more = pageTemplate(it.url, r2)?.second ?: 0
                if (more <= max) break
                max = more
            }
            Queue.check()
            update(ctx, id) { x -> x.bfTpl = tpl.first; x.bfMax = max; x.bfPage = max; x.bfText = if (found == null) "쪽 번호가 없어서 이 한 쪽만 받아요" else "마지막 ${max}쪽부터 시작" }
            it = list(ctx).firstOrNull { x -> x.id == id } ?: return true
        }
        val conf = Ftp.conf(ctx)
        val up = if (it.ftp && conf.ok) Ftp.Session(conf) else null
        try {
            val seenF = seenFile(ctx, id)
            val seen = LinkedHashSet<String>()
            try { JSONArray(seenF.readText()).let { a -> for (i in 0 until a.length()) seen.add(a.getString(i)) } } catch (e: Exception) {}
            val shapes = it.patterns.toSet()
            var page = it.bfPage
            var sum = it.total
            progress = { post, n -> Queue.note(ctx, title, "$post\n이 작품 ${n}장 · 누적 ${sum + n}장 · ${page}/${it.bfMax}쪽") }
            while (page >= 1) {
                val res = openList(ctx, it.bfTpl.replace("{N}", page.toString()), shapes)
                if (res.isEmpty()) return fail("${page}쪽이 안 열려서 멈춤")
                val posts = parseLinks(res).filter { l -> shapes.isEmpty() || shape(l) in shapes }
                // 쪽 안에서는 맨 아래(오래된) 글부터
                for (post in posts.reversed()) {
                    if (post in seen) continue
                    Queue.check()
                    if (Queue.urgent(ctx)) {
                        update(ctx, id) { x -> x.bfText = "${page}쪽까지 · 먼저 할 것 하고 이어 받아요" }
                        return false
                    }
                    lastFailed = 0
                    val tried = Queue.begin(ctx, r, post)
                    val n = if (tried) savePost(ctx, it, post, up) else 0
                    val lost = lastFailed
                    if (n == 0 || lost > 0) {
                        Queue.check()   // 인터넷이 끊겨 멈춘 것이면 '받은 글'로 치지 않음
                        Queue.addFailed(ctx, id, post, it.name, when {
                            !tried -> "받다가 앱이 여러 번 꺼져서 건너뜀"
                            n == 0 -> "그림을 못 받음"
                            else -> "${n}장 받음 · ${lost}장 빠짐"
                        }, n)
                    }
                    Queue.end(ctx, r)
                    seen.add(post)
                    runCatching { seenF.writeText(JSONArray(seen.toList().takeLast(50000)).toString()) }
                    sum += n
                    update(ctx, id) { x -> x.total += n; x.bfText = "${page}쪽 받는 중 (${it.bfMax}쪽 중) · 누적 ${x.total}장" }
                }
                Queue.check()
                page--
                update(ctx, id) { x -> x.bfPage = page.coerceAtLeast(0) }
            }
            val end = if (it.bfTpl.contains("{N}")) "처음부터 전부 받기 끝 · ${it.bfMax}쪽" else "이 한 쪽 다 받음 · 쪽 번호는 못 찾았어요"
            update(ctx, id) { x -> x.bfPage = 0; x.bfText = end }
            val missed = Queue.list(ctx).count { q -> q.kind == Queue.ONE && q.id == id }
            doneNote(ctx, it, end + (if (missed > 0) " · 못 받은 작품 ${missed}개는 받기 대기열에서 다시 받을 수 있어요" else ""))
        } finally {
            up?.close()
        }
        return true
    }
}

/** 예약된 때가 되면 깨어나서 대기열에 넣기만 함 (받기는 QueueWorker가 차례대로) */
class SchedWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val id = inputData.getLong("id", -1)
        if (Sched.list(applicationContext).any { x -> x.id == id && x.enabled }) Queue.add(applicationContext, Queue.SCHED, id)
        return Result.success()
    }
}

/** 예전 빌드가 걸어 둔 작업이 남아 있으면 대기열로 옮김 */
class BackfillWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val id = inputData.getLong("id", -1)
        if (Sched.list(applicationContext).any { x -> x.id == id && x.bfPage != 0 }) Queue.add(applicationContext, Queue.FULL, id)
        return Result.success()
    }
}

class OneWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        inputData.getString("post")?.let { p -> Sched.one(applicationContext, p, inputData.getString("folder")?.ifBlank { null } ?: "받은 작품") }
        return Result.success()
    }
}
