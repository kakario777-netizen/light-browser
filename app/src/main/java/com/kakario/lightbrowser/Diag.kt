package com.kakario.lightbrowser

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Debug
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 앱이 왜 꺼졌는지와 지금 메모리 (추측하지 않고 기록으로 보려고) */
object Diag {
    @Volatile private var on = false
    private fun file(ctx: Context) = File(ctx.filesDir, "crash.txt")
    private fun fmt() = SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA)

    @Synchronized fun install(ctx: Context) {
        if (on) return
        on = true
        val app = ctx.applicationContext
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val now = "[${fmt().format(Date())}] 빌드 ${build(app)}\n" + android.util.Log.getStackTraceString(e).take(5000)
                file(app).writeText(now + "\n\n" + (runCatching { file(app).readText() }.getOrDefault("")).take(10000))
            } catch (x: Throwable) {}
            old?.uncaughtException(t, e)
        }
    }

    private fun build(ctx: Context) = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (e: Exception) { "?" }

    fun memory(ctx: Context): String {
        val rt = Runtime.getRuntime()
        val mb = 1024 * 1024L
        val mi = ActivityManager.MemoryInfo()
        ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        return "앱 몫 ${(rt.totalMemory() - rt.freeMemory()) / mb}MB / 최대 ${rt.maxMemory() / mb}MB · " +
            "그 밖(그림·엔진) ${Debug.getNativeHeapAllocatedSize() / mb}MB · 폰 남은 메모리 ${mi.availMem / mb}MB / ${mi.totalMem / mb}MB"
    }

    fun text(ctx: Context): String {
        val sb = StringBuilder("빌드 ${build(ctx)} · 안드로이드 ${Build.VERSION.RELEASE} · ${Build.MODEL}\n지금 메모리: ${memory(ctx)}\n")
        val q = Queue.list(ctx)
        sb.append("대기열: 남은 것 ${q.count { it.fail.isEmpty() }}개 · 실패 ${q.count { it.fail.isNotEmpty() }}개\n\n---- 앱이 꺼진 기록 ----\n")
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val l = ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(ctx.packageName, 0, 10)
                if (l.isEmpty()) sb.append("없음\n")
                l.forEach { x ->
                    sb.append("${fmt().format(Date(x.timestamp))} · ${why(x.reason)} · 그때 메모리 ${x.pss / 1024}MB")
                    x.description?.let { d -> sb.append("\n    ").append(d.take(300)) }
                    sb.append('\n')
                }
            } catch (e: Exception) { sb.append("읽지 못함\n") }
        }
        runCatching { file(ctx).readText() }.getOrNull()?.let { sb.append("\n---- 오류 내용 ----\n").append(it) }
        return sb.toString()
    }

    private fun why(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "앱 오류로 튕김"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "엔진 오류로 튕김"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "메모리 부족으로 시스템이 끔"
        ApplicationExitInfo.REASON_ANR -> "응답 없음"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "자원을 너무 써서 시스템이 끔"
        ApplicationExitInfo.REASON_SIGNALED -> "시스템이 강제로 끔 (신호)"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "사용자가 끔"
        ApplicationExitInfo.REASON_EXIT_SELF -> "스스로 끝남"
        else -> "그 밖 ($r) · 업데이트 등"
    }
}
