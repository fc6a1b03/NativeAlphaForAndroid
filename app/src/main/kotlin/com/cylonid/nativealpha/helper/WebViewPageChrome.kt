
package com.cylonid.nativealpha.helper

import com.cylonid.nativealpha.util.ErrorReporter

import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.webkit.HttpAuthHandler
import android.webkit.WebView
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.cylonid.nativealpha.R
import com.cylonid.nativealpha.WebViewActivity
import com.cylonid.nativealpha.model.DataManager
import com.cylonid.nativealpha.model.AppErrorEntry
import com.cylonid.nativealpha.util.Const
import com.cylonid.nativealpha.util.LoadFailureClassifier
import com.cylonid.nativealpha.util.LocaleUtils
import com.cylonid.nativealpha.util.LocalNetworkAccessManager
import com.cylonid.nativealpha.util.NotificationUtils
import com.cylonid.nativealpha.util.WebViewDownloads
import com.cylonid.nativealpha.webevent.EventRuleStore
import com.cylonid.nativealpha.webevent.JsHookScript
import com.cylonid.nativealpha.webevent.WebeventRuntime
import com.google.android.material.snackbar.Snackbar
import java.net.URLEncoder
import java.util.Collections

/**
 * 页面加载 UI 处理器（重构刀 2，自 WebViewActivity 逐行迁移，零语义变更）。
 *
 * 职责：加载动物动画、白屏检测、自定义错误页、HTTP 认证对话框、
 * 安全导航（前进/后退/刷新兜底）、站内加载（HTTP 明文确认 + 自定义请求头）、
 * 下载监听装配。
 *
 * 设计约束：持有 Activity 实例引用（构造注入，非静态——防泄漏）；
 * 方法体与原实现逐行对应，行为差异零容忍。
 */
class WebViewPageChrome(private val activity: WebViewActivity) {

    private val TAG = "PageLoad"

    /** 上次主帧是否失败（错误页 finished 与真成功的区分依据） */
    private var lastMainFrameFailed = false

    /** 页面加载完成标记（白屏检测调度窗口判定） */
    private var pageLoadFinished = false

    private val blankScreenHandler = Handler(Looper.getMainLooper())

    /** 主帧导航窗口：onPageLoadStarted→onPageLoadFinished 之间为 true（进度配对观测用） */
    private var mainFrameNavActive = false

    /** 无导航进度回调计数（配对观测：对数级打点防刷屏） */
    private var progressWithoutNavCount = 0

    /**
     * 进度回调配对观测（2026-10-29 实机导出定谳：4 个会话进度回调连跑 4-6 秒
     * 而 onPageStarted 一次未触发——主帧没动子帧在动，加载耗时统计/健康登记/
     * 白屏检测全部漏挂）。阈值 5/25/100：正常加载也有零星进度回调先于
     * onPageStarted 到达（模拟器实测 97ms 窗口），首条即报会把每次正常加载
     * 污染成一条假 WARNING——第 5 条才报，窗口拉长才算异常；对数级打点
     * 上限每百次 3 条，INFO 洪泛不再重演。
     */
    fun noteProgressWithoutNav(progress: Int) {
        if (progress >= 100) return // 加载收尾的散落回调不算
        progressWithoutNavCount++
        if (progressWithoutNavCount == 5 || progressWithoutNavCount == 25 ||
            progressWithoutNavCount == 100
        ) {
            ErrorReporter.probe(
                activity, TAG, "progress_without_nav",
                fields = mapOf("count" to progressWithoutNavCount, "progress" to progress),
                level = AppErrorEntry.LEVEL_WARNING
            )
        }
        // 对数周期重启（每百次最多 3 条）
        if (progressWithoutNavCount >= 100) progressWithoutNavCount = 0
    }

    fun isMainFrameNavActive(): Boolean = mainFrameNavActive

    /** 页面是否已完成加载（加载后散落的子帧进度回调不算无导航异常） */
    fun isPageLoadFinished(): Boolean = pageLoadFinished

    /** 自定义请求头（initCustomHeaders 构建，loadURL 消费） */
    private var customHeaders: Map<String, String>? = null

    // ===== 页面加载生命周期（WebViewSiteContext 桥接的实现体） =====

    fun onPageLoadStarted() {
        // 新页面加载：重置白屏检测（进度从 0 重新计时）
        pageLoadFinished = false
        // 主帧导航窗口开启（onProgressChanged 配对观测：进度回调无主帧导航
        // = 子帧在动主帧没动，见 noteProgressWithoutNav）
        mainFrameNavActive = true
        progressWithoutNavCount = 0
        // 主帧失败标记清除（新导航开始——错误页 finished 不再误判成功）
        lastMainFrameFailed = false
        activity.lastProgress = 0
        activity.lastProgressTime = System.currentTimeMillis()
        // 加载动画计时起点（短暂显示窗口判定）
        activity.pageLoadStartTime2 = System.currentTimeMillis()
        scheduleBlankScreenCheck()
        // 网页事件 hook 注入（P5：仅配规则站，幂等脚本；未配站零开销）
        activity.wv?.let { webview ->
            WebeventRuntime.hookScriptFor(activity.webappID)?.let { script ->
                webview.evaluateJavascript(script, null)
            }
        }
    }

    fun onPageLoadFinished() {
        // 加载完成：取消白屏检测（避免误判）
        pageLoadFinished = true
        // 主帧导航窗口关闭（此后散落的进度回调按无导航观测）
        mainFrameNavActive = false
        cancelBlankScreenCheck()
        // 页面加载完成：隐藏加载页动物动画
        stopLoadingAnimal()
        // hook 存活探针：规则失效显式提示的数据源——注入过的幂等标记在
        // SPA 换文档/站点改版后是否仍在（站点改版致 hook 挂载失败时，
        // 规则入口卡显示「可能失效」而非静默无效）
        if (!lastMainFrameFailed &&
            EventRuleStore.hasActiveRules(activity.webappID)
        ) {
            activity.wv?.evaluateJavascript(
                "String(window." + JsHookScript.IDEMPOTENCY_FLAG + " === true)"
            ) { result ->
                WebeventRuntime.onHookProbe(
                    activity.webappID, result?.contains("true") == true
                )
            }
        }
    }

    // ===== 安全导航（内核态异常兜底） =====

    /** 安全前进（WebView 状态异常时不崩溃——手势误触/内核态异常兜底） */
    fun safeGoForward() {
        try {
            val wv = activity.wv
            if (wv != null && wv.canGoForward()) wv.goForward()
        } catch (e: Exception) {
            android.util.Log.w("WebViewActivity", "safeGoForward failed", e)
        }
    }

    /** 安全后退（WebView 状态异常时回落到系统返回） */
    fun safeBackPressed() {
        try {
            val wv = activity.wv
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            } else {
                activity.onBackPressed()
            }
        } catch (e: Exception) {
            android.util.Log.w("WebViewActivity", "safeBackPressed failed", e)
        }
    }

    /** 安全刷新（reload 异常兜底） */
    fun safeReload() {
        try {
            activity.wv?.reload()
        } catch (e: Exception) {
            android.util.Log.w("WebViewActivity", "safeReload failed", e)
        }
    }

    // ===== 加载页动物动画 =====

    /**
     * 启动加载页动物走路动画（LottieAnimationView）+ 主题背景。
     * 素材授权（LottieFiles Free License）与修改说明集中维护在
     * THIRD_PARTY_NOTICES.md 第 1 节（此处不再重复）。
     */
    fun startLoadingAnimal() {
        try {
            val loadingAnimal = activity.loadingAnimal ?: return
            // 主题背景同步显示：加载期 WebView 内容未渲染，铺主题色防深色白屏
            val loadingBg = activity.loadingBg
            if (loadingBg != null && loadingBg.visibility != View.VISIBLE) {
                loadingBg.visibility = View.VISIBLE
            }
            if (loadingAnimal.visibility != View.VISIBLE) {
                loadingAnimal.visibility = View.VISIBLE
            }
            // 已在播不重启（onPageStarted 可能连续触发），避免从头闪帧
            if (!loadingAnimal.isAnimating) {
                loadingAnimal.playAnimation()
            }
        } catch (ignored: Exception) {
            // 动画启动失败不影响主功能
        }
    }

    /** 停止并隐藏加载页动物动画 + 主题背景（cancel 复位进度，下次从头播） */
    fun stopLoadingAnimal() {
        try {
            val loadingBg = activity.loadingBg
            if (loadingBg != null && loadingBg.visibility != View.GONE) {
                loadingBg.visibility = View.GONE
            }
            val loadingAnimal = activity.loadingAnimal ?: return
            loadingAnimal.cancelAnimation()
            loadingAnimal.visibility = View.GONE
        } catch (ignored: Exception) {
        }
    }

    // ===== 白屏检测 =====

    /**
     * 白屏检测：进度在 20s 内无推进 → 判定加载卡死，加载错误页并提示重试。
     * 只在新页面加载开始后计时，进度推进即重置；加载完成即取消。
     * AI 流式页进度持续推进（onProgressChanged 持续回调），不会误判。
     */
    fun scheduleBlankScreenCheck() {
        blankScreenHandler.removeCallbacks(blankScreenCheck)
        if (!pageLoadFinished) {
            blankScreenHandler.postDelayed(blankScreenCheck, Const.BLANK_SCREEN_TIMEOUT_MS.toLong())
        }
    }

    fun cancelBlankScreenCheck() {
        blankScreenHandler.removeCallbacks(blankScreenCheck)
    }

    private val blankScreenCheck = Runnable { handleBlankScreen() }

    private fun handleBlankScreen() {
        if (pageLoadFinished || activity.wv == null) return
        val idle = System.currentTimeMillis() - activity.lastProgressTime
        if (idle >= Const.BLANK_SCREEN_TIMEOUT_MS && activity.lastProgress < 100) {
            ErrorReporter.probe(activity, TAG, "blank_screen_triggered",
                fields = mapOf(
                    "idleMs" to idle,
                    "progress" to activity.lastProgress,
                    // 错误页码并入主条（白屏路径恒 timeout——loadCustomErrorPage
                    // 不再重复打 error_page，三连并一）
                    "code" to "timeout"
                ))
            // Android 17 LNA 双形态判定：私网未授权的拦截在 API 37 GA 镜像
            // 实测为连接静默挂起（无 onReceivedError 回调，坑位 21 的 opt-in
            // 镜像才有回调）——白屏检测是唯一出场路径，timeout 错误页必须
            // 按权限语义渲染（hint+授权按钮），否则用户只看到「网络不可达」
            // 误导文案且无自救入口；判定命中的同时补 lna_blocked 探针取证
            // （该形态下基类 onReceivedError 的探针不触发）
            val targetUrl = activity.wv?.url ?: activity.urlOnFirstPageload
            val lnaNeeded = LocalNetworkAccessManager.needsPermission(activity, targetUrl)
            if (lnaNeeded) {
                ErrorReporter.probe(activity, TAG, "lna_blocked",
                    fields = mapOf("form" to "silent_hang", "url" to targetUrl))
            }
            // 加载卡死：加载本地错误页（带重试），避免白屏挂起
            activity.runOnUiThread {
                NotificationUtils.showInfoSnackbar(
                    activity,
                    activity.getString(R.string.blank_screen_detected),
                    Snackbar.LENGTH_LONG
                )
                // 加载中断：重置计时起点，避免错误页误计为页面加载耗时
                activity.pageLoadStartTime = 0
                activity.wv!!.stopLoading()
                loadCustomErrorPage(
                    "timeout", activity.getString(R.string.blank_screen_detected), lnaNeeded,
                    probe = false
                )
            }
        }
    }

    // ===== 自定义错误页 =====

    /**
     * 加载自定义错误页（M3 靛蓝统一风格，替代系统默认白屏）。
     * 带错误码/描述参数（query 传入，页面显示开发者向信息）。
     * 语言：跟随 LocaleUtils（zh/en）。
     * 字体/页面缩放：跟随当前生效配置（与页面同一套，不再有独立缩放）。
     *
     * [forcePermissionReason]：调用方已判定为 Android 17 LNA 静默挂起形态
     * （无错误回调，desc 无法携带 net::ERR_*）时强制按权限语义渲染 reason
     * 行与授权按钮——timeout 码本身分类不出权限拦截，必须由调用方传位。
     */
    fun loadCustomErrorPage(
        code: String?, desc: String?, forcePermissionReason: Boolean = false,
        probe: Boolean = true
    ) {
        val wv = activity.wv ?: return
        // 白屏检测路径不重复打点（blank_screen_triggered 已是主条且并 code
        // 字段——三连并一，实测每次白屏省 2 条）；onReceivedError 主帧路径
        // 默认打（该入口无前置主条）
        if (probe) {
            ErrorReporter.probe(activity, TAG, "error_page", fields = mapOf("code" to (code ?: "")))
        }
        // 主帧失败标记：错误页自身也会回调 onPageFinished——finished 时
        // 据此区分「真成功」与「失败页完成」，避免误停断线监视
        lastMainFrameFailed = true
        try {
            // 缩放跟随生效配置（原固定 130 独立配置已废弃）
            val webapp = activity.webapp
            if (webapp != null) {
                wv.settings.textZoom = webapp.textZoom
                activity.applyPageZoom()
            }
            val lang = LocaleUtils.fileEnding
            val safeCode = code ?: ""
            val safeDesc = desc ?: ""
            // 本地化原因行（分类驱动）：证书/地址类终态给出可行动提示，
            // 瞬态失败引导手动重试（自动恢复已移除，用户定调）
            val kind = if (forcePermissionReason) {
                LoadFailureClassifier.Kind.PERMISSION
            } else {
                LoadFailureClassifier.classify(safeCode, safeDesc)
            }
            val reasonRes = when (kind) {
                LoadFailureClassifier.Kind.SECURITY -> R.string.load_failure_hint_security
                LoadFailureClassifier.Kind.BAD_ADDRESS -> R.string.load_failure_hint_bad_address
                LoadFailureClassifier.Kind.PERMISSION -> R.string.load_failure_hint_permission
                LoadFailureClassifier.Kind.RETRYABLE -> R.string.load_failure_hint_retryable
            }
            val encodedReason = URLEncoder.encode(activity.getString(reasonRes), "UTF-8")
            // URL 编码 desc（含空格/特殊字符安全）
            val encodedDesc = URLEncoder.encode(safeDesc, "UTF-8")
            // 分类 key 独立传参（reason 传的是本地化文案，不可作判定依据）——
            // HTML 据此控制 LNA 授权按钮显隐（permission 时显示）
            val kindKey = kind.name.lowercase()
            wv.loadUrl(
                Const.ERROR_SITE_URL_PREFIX + "error_" + lang
                    + ".html?code=" + safeCode + "&desc=" + encodedDesc
                    + "&reason=" + encodedReason + "&kind=" + kindKey
            )
        } catch (ignored: Exception) {
            // 错误页加载失败静默（保持现状）
        }
    }

    // ===== HTTP Basic 认证对话框 =====

    fun showHttpAuthDialog(handler: HttpAuthHandler, host: String, realm: String) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_http_auth, null)
        AlertDialog.Builder(activity)
            .setView(view)
            .setTitle(activity.getString(R.string.http_auth_title))
            .setMessage(activity.getString(R.string.enter_http_auth_credentials, realm, host))
            .setPositiveButton(activity.getString(R.string.ok)) { _, _ ->
                val username = view.findViewById<EditText>(R.id.username)
                    .text.toString()
                val password = view.findViewById<EditText>(R.id.password)
                    .text.toString()
                handler.proceed(username, password)
            }
            .setNegativeButton(activity.getString(R.string.cancel)) { _, _ -> handler.cancel() }
            .show()
    }

    // ===== 站内加载（自定义请求头 + HTTP 明文确认） =====

    fun initCustomHeaders(saveData: Boolean): Map<String, String> {
        val extraHeaders = HashMap<String, String>()
        extraHeaders["DNT"] = "1"
        extraHeaders["X-REQUESTED-WITH"] = ""
        extraHeaders["Accept-Language"] = LocaleUtils.acceptLanguage
        if (saveData) {
            extraHeaders["Save-Data"] = "on"
        }
        customHeaders = Collections.unmodifiableMap(extraHeaders)
        return customHeaders!!
    }

    fun loadURL(view: WebView, url: String) {
        // 用当前装配实例而非重查 DataManager：瞬态浏览（负 ID，扫码/外部链接）
        // 不在册——getWebApp(-1) 恒 null 会把瞬态页误 finish（域名路由瞬态
        // 浏览秒退实锤，扫码路径同踩）。activity.webapp 由 handleIntent 装配
        // （在册站点=同一 getWebApp 来源，语义等价；null 时 proceedSetup 已 finish）
        val webApp = activity.webapp ?: return
        if (url.contains("http://") && !webApp.isAllowHttp) {
            val builder = AlertDialog.Builder(activity)

            builder.setTitle(activity.getString(R.string.no_https_dialog_title))
            builder.setMessage(activity.getString(R.string.no_https_dialog_msg))
            builder.setIcon(android.R.drawable.ic_dialog_alert)
            builder.setPositiveButton(activity.getString(R.string.no_https_dialog_accept)) { _, _ ->
                // 必须写回列表内的存储实例（ignoreOverride=true 取活对象）——
                // 上方 webApp 在 override=false 时是合并副本，改副本保存会静默丢失
                val stored =
                    DataManager.getInstance().getWebAppIgnoringGlobalOverride(activity.webappID, true)
                if (stored != null) {
                    stored.isAllowHttp = true
                    stored.isOverrideGlobalSettings = true
                    // 统一写收口：发射 flow（设置页返回后列表/设置即时反映）+ 触发持久化
                    DataManager.getInstance().commitChanges()
                }
                view.loadUrl(url, customHeaders!!)
            }
            builder.setNegativeButton(activity.getString(android.R.string.cancel)) { _, _ ->
                activity.finish()
            }
            val dialog = builder.create()
            dialog.show()
        } else {
            view.loadUrl(url, customHeaders!!)
        }
    }

    // ===== 下载监听 =====

    /** 装配下载监听：实现收编 WebViewDownloads（宿主/矩阵同源，矩阵此前缺失） */
    fun installDownloadListener(webview: WebView) {
        WebViewDownloads.install(webview, activity)
    }
}
