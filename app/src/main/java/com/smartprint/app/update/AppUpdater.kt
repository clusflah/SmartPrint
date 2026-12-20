package com.smartprint.app.update

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** 只给更新安装包用的 FileProvider（独立类名，避免与已有 FileProvider 冲突） */
class UpdateFileProvider : FileProvider()

/**
 * 应用内更新：查询 GitHub Releases 最新正式版，比当前版本新就提示，下载安装包校验包名与签名后交给系统安装。
 *  - 自动检查（[autoCheck]）：打开 App 时最多 20 小时查一次，失败不打扰；用户点了“跳过此版本”的不再提示
 *  - 手动检查（[checkNow]）：关于弹窗里的“检查更新”，结果都会反馈给用户
 */
class AppUpdater(
    /** 例如 "clusflah/SmartPrint" */
    private val repo: String,
    /** 哪些发布 tag 算数 */
    private val acceptTag: (String) -> Boolean = { true },
    /** 从 Release 资产名列表里挑出适合当前应用的 APK；没有返回 null */
    private val pickAsset: (List<String>) -> String?,
) {
    class Release(
        val tag: String,
        val notes: String,
        val url: String,
        val fileName: String,
        val size: Long,
        val page: String,
    )

    private val main = Handler(Looper.getMainLooper())

    /** 当前已安装的版本号（versionName） */
    fun currentVersion(context: Context): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "0"

    /** 查询最新的可用正式发布；网络或状态异常时抛出异常 */
    fun fetchLatest(): Release? {
        val conn = URL("https://api.github.com/repos/$repo/releases?per_page=20").openConnection() as HttpURLConnection
        val text = try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", repo)
            if (conn.responseCode !in 200..299) throw IOException("GitHub HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val list = JSONArray(text)
        for (i in 0 until list.length()) {
            val r = list.getJSONObject(i)
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val tag = r.optString("tag_name")
            if (!acceptTag(tag)) continue
            val assets = r.optJSONArray("assets") ?: continue
            val names = (0 until assets.length()).map { assets.getJSONObject(it).optString("name") }
            val pick = pickAsset(names) ?: continue
            val a = assets.getJSONObject(names.indexOf(pick))
            return Release(
                tag = tag,
                notes = r.optString("body"),
                url = a.optString("browser_download_url"),
                fileName = pick,
                size = a.optLong("size"),
                page = r.optString("html_url"),
            )
        }
        return null
    }

    /** 打开 App 时调用：每 20 小时最多自动检查一次，有新版本才弹窗 */
    fun autoCheck(activity: Activity, isEnglish: Boolean = false) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last_check", 0) < 20 * 60 * 60 * 1000L) return
        prefs.edit().putLong("last_check", now).apply()
        Thread {
            val rel = runCatching { fetchLatest() }.getOrNull() ?: return@Thread
            if (!isNewer(rel.tag, currentVersion(activity)) || rel.tag == prefs.getString("skipped", null)) return@Thread
            main.post {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    showRelease(activity, rel, auto = true, isEnglish = isEnglish)
                }
            }
        }.start()
    }

    /** 手动检查更新 */
    fun checkNow(activity: Activity, isEnglish: Boolean = false) {
        Toast.makeText(
            activity,
            if (isEnglish) "Checking for updates…" else "正在检查更新…",
            Toast.LENGTH_SHORT,
        ).show()
        Thread {
            val result = runCatching { fetchLatest() }
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val rel = result.getOrElse {
                    val detail = it.message ?: it.javaClass.simpleName
                    Toast.makeText(
                        activity,
                        if (isEnglish) {
                            "Update check failed: $detail (GitHub access may require a proxy)"
                        } else {
                            "检查更新失败：$detail（访问 GitHub 可能需要代理）"
                        },
                        Toast.LENGTH_LONG,
                    ).show()
                    return@post
                }
                if (rel == null || !isNewer(rel.tag, currentVersion(activity))) {
                    val ver = currentVersion(activity)
                    Toast.makeText(
                        activity,
                        if (isEnglish) "Already up to date (v$ver)" else "已是最新版本（$ver）",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    showRelease(activity, rel, auto = false, isEnglish = isEnglish)
                }
            }
        }.start()
    }

    private fun showRelease(activity: Activity, rel: Release, auto: Boolean, isEnglish: Boolean) {
        val notes = rel.notes.trim().let { if (it.length > 1500) it.take(1500) + "…" else it }
        val size = if (rel.size > 0) {
            if (isEnglish) "APK %.1f MB\n\n".format(rel.size / 1048576.0)
            else "安装包 %.1f MB\n\n".format(rel.size / 1048576.0)
        } else ""
        val ver = currentVersion(activity)
        AlertDialog.Builder(activity)
            .setTitle(if (isEnglish) "Update Available ${rel.tag}" else "发现新版本 ${rel.tag}")
            .setMessage(if (isEnglish) "Current version $ver\n$size$notes" else "当前版本 $ver\n$size$notes")
            .setPositiveButton(if (isEnglish) "Download & Install" else "下载并安装") { _, _ ->
                download(activity, rel, isEnglish)
            }
            .setNegativeButton(if (isEnglish) "Later" else "以后再说", null)
            .apply {
                if (auto) {
                    setNeutralButton(if (isEnglish) "Skip Version" else "跳过此版本") { _, _ ->
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("skipped", rel.tag).apply()
                    }
                } else if (rel.page.isNotBlank()) {
                    setNeutralButton(if (isEnglish) "Web Download" else "网页下载") { _, _ ->
                        openPage(activity, rel.page)
                    }
                }
            }
            .show()
    }

    private fun download(activity: Activity, rel: Release, isEnglish: Boolean) {
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = rel.size <= 0
        }
        val label = TextView(activity).apply {
            text = if (isEnglish) "Downloading ${rel.fileName}" else "正在下载 ${rel.fileName}"
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(label)
            addView(bar)
        }
        val cancelled = AtomicBoolean(false)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (isEnglish) "Downloading Update" else "下载更新")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(if (isEnglish) "Cancel" else "取消") { _, _ -> cancelled.set(true) }
            .show()
        Thread {
            val dir = File(activity.cacheDir, DIR).apply { deleteRecursively(); mkdirs() }
            val safeName = rel.fileName.replace(Regex("""[\\/:*?"<>|]"""), "_")
            val file = File(dir, safeName)
            val result = runCatching {
                val conn = URL(rel.url).openConnection() as HttpURLConnection
                try {
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 30_000
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", repo)
                    if (conn.responseCode !in 200..299) {
                        throw IOException(if (isEnglish) "Download failed HTTP ${conn.responseCode}" else "下载失败 ${conn.responseCode}")
                    }
                    val total = conn.contentLengthLong.takeIf { it > 0 } ?: rel.size
                    var done = 0L
                    var shown = -1
                    conn.inputStream.use { ins ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelled.get()) throw InterruptedException()
                                val n = ins.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else -1
                                if (pct != shown) {
                                    shown = pct
                                    main.post {
                                        if (pct >= 0) {
                                            bar.isIndeterminate = false
                                            bar.progress = pct
                                        }
                                        val pctText = if (pct >= 0) "$pct%" else ""
                                        label.text = if (isEnglish) {
                                            "Downloading ${rel.fileName}  $pctText"
                                        } else {
                                            "正在下载 ${rel.fileName}  $pctText"
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                // 核对包名与签名证书一致：防止下载错误版本或中间人篡改 APK
                verifyApkMatchesInstalled(activity, file, isEnglish)
                file
            }
            main.post {
                runCatching { dialog.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@post
                result.onSuccess { install(activity, it, isEnglish) }.onFailure { e ->
                    if (e is InterruptedException) return@onFailure
                    val detail = e.message ?: e.javaClass.simpleName
                    AlertDialog.Builder(activity)
                        .setTitle(if (isEnglish) "Download Failed" else "下载失败")
                        .setMessage(
                            if (isEnglish) {
                                "$detail\n\nGitHub access may require a proxy, or you can download manually in a browser."
                            } else {
                                "$detail\n\n访问 GitHub 可能需要代理；也可以到网页上手动下载。"
                            }
                        )
                        .setPositiveButton(if (isEnglish) "Open Web Page" else "去网页下载") { _, _ ->
                            openPage(activity, rel.page)
                        }
                        .setNegativeButton(if (isEnglish) "Close" else "关闭", null)
                        .show()
                }
            }
        }.start()
    }

    private fun install(activity: Activity, file: File, isEnglish: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle(if (isEnglish) "Permission Required" else "需要允许安装应用")
                .setMessage(
                    if (isEnglish) {
                        "Please allow this app to install unknown apps in Settings, then return and tap Install."
                    } else {
                        "第一次更新要允许这个 App“安装未知应用”。打开设置开启后返回，再点“安装”。"
                    }
                )
                .setPositiveButton(if (isEnglish) "Settings" else "去设置") { _, _ ->
                    runCatching {
                        activity.startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                        )
                    }
                    AlertDialog.Builder(activity)
                        .setMessage(if (isEnglish) "Tap Install after enabling permission." else "开启后点“安装”。")
                        .setPositiveButton(if (isEnglish) "Install" else "安装") { _, _ -> install(activity, file, isEnglish) }
                        .setNegativeButton(if (isEnglish) "Cancel" else "取消", null)
                        .show()
                }
                .setNegativeButton(if (isEnglish) "Cancel" else "取消", null)
                .show()
            return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.update", file)
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }.onFailure {
            Toast.makeText(
                activity,
                if (isEnglish) "Unable to open installer: ${it.message}" else "无法打开安装程序：${it.message}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun verifyApkMatchesInstalled(activity: Activity, file: File, isEnglish: Boolean) {
        val pm = activity.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = pm.getPackageArchiveInfo(file.path, flags)
            ?: throw IllegalStateException(if (isEnglish) "Corrupted or invalid APK file" else "安装包无法解析或已损坏")
        if (archiveInfo.packageName != activity.packageName) {
            throw IllegalStateException(
                if (isEnglish) "APK package mismatch (${archiveInfo.packageName})"
                else "安装包不是这个 App 的（${archiveInfo.packageName}）"
            )
        }
        val installedInfo = pm.getPackageInfo(activity.packageName, flags)
        val installedDigests = extractCertDigests(installedInfo)
        val archiveDigests = extractCertDigests(archiveInfo)
        if (installedDigests.isEmpty() || archiveDigests.isEmpty() || installedDigests.intersect(archiveDigests).isEmpty()) {
            throw IllegalStateException(
                if (isEnglish) "APK signature mismatch; installation rejected"
                else "安装包签名与当前应用不一致，已拒绝安装"
            )
        }
    }

    private fun extractCertDigests(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo ?: return emptySet()
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun openPage(activity: Activity, url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    companion object {
        private const val PREFS = "app_update"
        private const val DIR = "updates"

        /** 版本号里的数字依次比较：v1.10.0 > 1.9.2 */
        fun isNewer(remote: String, current: String): Boolean {
            val a = Regex("\\d+").findAll(remote).map { it.value.toLong() }.toList()
            val b = Regex("\\d+").findAll(current).map { it.value.toLong() }.toList()
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }

        /** 优先匹配 SmartPrint-*.apk，兜底任一 .apk */
        fun pickSmartPrintAsset(names: List<String>): String? =
            names.firstOrNull { it.startsWith("SmartPrint-") && it.endsWith(".apk") }
                ?: names.firstOrNull { it.endsWith(".apk") }

        /** 当前设备支持的 ABI 列表 */
        val abis: List<String> get() = Build.SUPPORTED_ABIS.toList()
    }
}

/** 智印助手的更新来源：GitHub 上 SmartPrint 的 Release，安装包 SmartPrint-vX.Y.Z-release.apk */
val appUpdater = AppUpdater(
    repo = "clusflah/SmartPrint",
    pickAsset = AppUpdater::pickSmartPrintAsset,
)
