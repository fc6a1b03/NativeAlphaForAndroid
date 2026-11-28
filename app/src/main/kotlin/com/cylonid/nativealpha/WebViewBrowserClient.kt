package com.cylonid.nativealpha

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.View
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.cylonid.nativealpha.model.AppErrorEntry
import com.cylonid.nativealpha.util.Const
import com.cylonid.nativealpha.util.ErrorReporter
import com.cylonid.nativealpha.model.ErrorType
import com.cylonid.nativealpha.util.FeatureMetrics
import com.cylonid.nativealpha.util.LoadFailureClassifier
import com.cylonid.nativealpha.util.LocalNetworkAccessManager
import com.cylonid.nativealpha.util.NotificationUtils
import com.google.android.material.snackbar.Snackbar

/**
 * WebViewClient 基类：站点行为的唯一同源实现——页面开始/结束/错误回调、
 * SSL 拦截、请求拦截与 URL 分流、统计埋点。
 *
 * QA 基类抽取（P4 第 0 步）：原 CustomBrowser 直连 WebViewActivity 的触点
 * 全部改为 [WebViewSiteContext] 注入，宿主 Activity 与矩阵格各自提供实现。
 * 行为迁移为逐行对应（机械重构零语义变更），宿主回归由既有单测 + release
 * 冒烟保障。
 *
 * 渲染进程崩溃处置是唯一 open 分歧点：宿主子类 [CustomBrowser] 提示并
 * finish；矩阵子类回错误态并调度批量恢复（共享渲染进程全窗同死，D3/A）。
 */
@SuppressLint("MissingOnRenderProcessGone")
internal abstract class SiteWebViewClient(
    protected val site: WebViewSiteContext
) : WebViewClient() {
    // 注：onRenderProcessGone 已在下方 override 并实现崩溃恢复；lint 在此类定义处误报，
    // 因方法签名包含 API 26+ 的 RenderProcessGoneDetail，minSdk=31 已完全支持。

    /** 桌面模式视口脚本是否已随当前文档注入（新导航在 onPageStarted 重置） */
    private var viewportInjectedForCurrentDoc = false

    /** retry 探针冷却时刻（连点合并：一次白屏用户连点 8 次=8 条无信息增量） */
    private var lastRetryProbeAt = 0L

    override fun onReceivedHttpAuthRequest(
        view: WebView,
        handler: HttpAuthHandler,
        authHost: String,
        realm: String
    ) {
        site.onHttpAuthRequested(handler, authHost, realm)
    }

    override fun onPageFinished(view: WebView, url: String) {
        // 加载完成：宿主收尾加载 UI（取消白屏检测/停加载动画）
        site.onPageLoadFinished()
        // 主帧耗时：统计与探针共用同一份，先取值再清零（先清零后取值会让
        // page_loaded 探针永远拿不到时间戳——v2.4.7 及之前从未触发的死代码）
        val durationMs = site.pageLoadStartTime.takeIf { it > 0 }
            ?.let { System.currentTimeMillis() - it }
        if (durationMs != null) {
            // 统计埋点：主体加载耗时（started 到 finished）
            site.recordPageLoadDuration(durationMs)
            site.pageLoadStartTime = 0
        }
        // 统计埋点：缓存占用（cacheDir + WebStorage，异步不阻塞）
        site.recordCacheUsage()
        // 站点健康登记（presence 语义）：真实页面 finished → 健康。错误页
        // （file:///android_asset）与 about:blank 不算站点可达证据
        if (url.startsWith("http")) {
            com.cylonid.nativealpha.util.SiteHealthRegistry.markSuccess(site.webappId)
            // 主帧耗时探针（>10s 标 slow）：页面越来越重的客观证据链
            if (durationMs != null) {
                ErrorReporter.probe(
                    site.siteContext, "PageLoad", "page_loaded",
                    fields = mapOf("ms" to durationMs, "slow" to (durationMs > 10_000))
                )
            }
        }
        if (url == "about:blank") {
            site.showCustomErrorPage("blank", "")
        }
        view.evaluateJavascript(
            "document.addEventListener(\"visibilitychange\"," +
                "function (event) {event.stopImmediatePropagation();},true);", null
        )
        // 移除图片 title/alt 属性（防止 WebView 查看图片时显示图片名浮层遮挡）。
        // MutationObserver 持续清除（SPA 动态图片）；busy 标志防递归
        // （clean 修改属性会再触发 observer）
        view.evaluateJavascript(
            "(function(){"
                + "var busy=false;"
                + "var clean=function(){"
                + "if(busy)return;busy=true;"
                + "document.querySelectorAll('img').forEach(function(i){i.removeAttribute('title');i.removeAttribute('alt');});"
                + "busy=false;"
                + "};"
                + "clean();"
                + "if(document.body){"
                + "var mo=new MutationObserver(function(){clean();});"
                + "mo.observe(document.body,{childList:true,subtree:true,attributes:true,attributeFilter:['title','alt']});"
                + "}"
                + "})()",
            null
        )
        // 页面缩放：zoomBy 模拟捏合（对移动版自适应页面可靠）
        site.applyPageZoom()
        super.onPageFinished(view, url)
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        // 新文档：桌面视口脚本待重新注入（SPA 软路由不触发本回调，文档未换不重注）
        viewportInjectedForCurrentDoc = false
        // 新页面加载：宿主重置加载 UI 状态（白屏检测/进度计时/动画起点）
        site.onPageLoadStarted()
        // 导航时间线（刷新定谳：与 error_page/blank_screen 对齐判读）。
        // 壳内错误页（file:///android_asset/errorSite/）是确定性导航非站点
        // 行为，不打——真实站点导航才进时间线（白屏路径 page_nav 由
        // blank_screen_triggered 主条代表，三连并一）
        if (!url.startsWith(Const.ERROR_SITE_URL_PREFIX)) {
            ErrorReporter.probe(site.siteContext, "PageLoad", "page_nav", fields = mapOf("url" to url))
        }
        // 统计埋点：记录加载开始时间
        site.pageLoadStartTime = System.currentTimeMillis()
        super.onPageStarted(view, url, favicon)
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError?
    ) {
        super.onReceivedError(view, request, error)
        // 仅主框架错误处理（子资源错误不统计防噪音）
        if (request.isForMainFrame) {
            val code = error?.errorCode?.toString() ?: "unknown"
            val desc = error?.description?.toString() ?: ""
            // 统计埋点：记录页面错误
            site.recordPageError(ErrorType.NETWORK.name, code, desc)
            // LNA 拦截探针（事件级，Android 17 私网门禁实锤取证——坑位 21
            // 模拟器单镜像观测升级为常驻结构化现场；url 由 ErrorReporter
            // 统一去 query/fragment 脱敏，调用点不自行截断）
            if (LoadFailureClassifier.classify(code, desc) ==
                LoadFailureClassifier.Kind.PERMISSION
            ) {
                ErrorReporter.probe(
                    site.siteContext, "PageLoad", "lna_blocked",
                    fields = mapOf("url" to (request.url?.toString() ?: ""))
                )
            }
            // 记录重试目标 + 加载自定义错误页（不显示系统默认白屏）
            site.retryUrl = request.url?.toString() ?: site.urlOnFirstPageload
            site.showCustomErrorPage(code, desc)
            // 站点健康登记（presence 语义）：主帧失败 → 失联
            com.cylonid.nativealpha.util.SiteHealthRegistry.markFailure(site.webappId)
            // 后续动作站点自决（模板方法）：宿主无自动恢复（用户定调：自动
            // 整页刷新会毁掉会话状态），矩阵格覆写以启动断线监视
            onMainFrameLoadFailed(code, desc)
        }
    }

    /** 主帧加载失败后的站点分歧动作（默认无；矩阵格覆写启动断线监视） */
    protected open fun onMainFrameLoadFailed(code: String, desc: String) {}

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse
    ) {
        super.onReceivedHttpError(view, request, errorResponse)
        // 统计埋点：HTTP 状态码错误（主框架）
        if (request.isForMainFrame) {
            site.recordPageError(
                ErrorType.HTTP.name,
                errorResponse.statusCode.toString(),
                "HTTP error"
            )
        }
    }

    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail
    ): Boolean {
        // 渲染进程崩溃/OOM：统计埋点后交由子类清理（宿主 finish / 矩阵格错误态）
        site.recordPageError(ErrorType.RENDER.name, ErrorType.RENDER.code, "Render process gone")
        ErrorReporter.probe(
            site.siteContext, "PageLoad", "render_gone",
            fields = mapOf("didCrash" to detail.didCrash()),
            level = AppErrorEntry.LEVEL_WARNING
        )
        // 观测门面接线（P6）：渲染进程崩溃属可恢复资源事件（矩阵已可单窗
        // 恢复/宿主提示重建）——WARNING 级留档，非应用致命缺陷
        FeatureMetrics.reportError(
            "webview", "RenderGone", "render process gone",
            level = AppErrorEntry.LEVEL_WARNING
        )
        return onRenderCrashCleanup(view)
    }

    /**
     * 渲染崩溃清理——宿主/矩阵唯一行为分歧点。
     * 返回 true 阻止系统终止应用（崩溃已被处置）。
     */
    protected abstract fun onRenderCrashCleanup(view: WebView): Boolean

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        if (site.urlOnFirstPageload == "") site.urlOnFirstPageload = request.url.toString()

        val webapp = site.webapp
        if (webapp != null && webapp.isBlockThirdPartyRequests) {
            val uri = request.url
            val webappUri = webapp.baseUrl.toUri()

            if (uri.host != null) {
                if (!uri.host!!.endsWith(webappUri.host!!)) {
                    return WebResourceResponse("text/plain", "utf-8", null)
                }
            }
        }
        return super.shouldInterceptRequest(view, request)
    }

    @SuppressLint("WebViewClientOnReceivedSslError")
    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError
    ) {
        // 业务设计：专家设置中可开启"忽略 SSL 错误"；默认情况下弹出对话框让用户自主选择
        // 是否继续访问（常用于自签名证书站点）。此行为由用户配置驱动，非默认放行。
        // This option is hidden in "expert settings"
        val webapp = site.webapp
        if (webapp != null && webapp.isIgnoreSslErrors) {
            handler.proceed()
            return
        }

        // 统计埋点：SSL 错误
        site.recordPageError(
            ErrorType.SSL.name, error.primaryError.toString(), "SSL error"
        )

        val context = site.siteContext
        val builder = AlertDialog.Builder(context)

        var message = context.getString(R.string.ssl_error_msg_line1) + " "
        when (error.primaryError) {
            SslError.SSL_UNTRUSTED ->
                message += context.getString(R.string.ssl_error_unknown_authority) + "\n"
            SslError.SSL_EXPIRED ->
                message += context.getString(R.string.ssl_error_expired) + "\n"
            SslError.SSL_IDMISMATCH ->
                message += context.getString(R.string.ssl_error_id_mismatch) + "\n"
            SslError.SSL_NOTYETVALID ->
                message += context.getString(R.string.ssl_error_notyetvalid) + "\n"
        }
        message += context.getString(R.string.ssl_error_msg_line2) + "\n"

        builder.setTitle(context.getString(R.string.ssl_error_title))
        builder.setMessage(message)
        builder.setIcon(android.R.drawable.ic_dialog_alert)
        builder.setPositiveButton(context.getString(android.R.string.cancel)) { _, _ ->
            handler.cancel()
        }
        builder.setNegativeButton(context.getString(R.string.load_anyway)) { _, _ ->
            handler.proceed()
        }
        val dialog = builder.create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            .setTextColor(
                ContextCompat.getColor(
                    context, android.R.color.holo_red_dark
                )
            )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            .setTextColor(
                ContextCompat.getColor(
                    context, android.R.color.holo_green_dark
                )
            )
    }

    override fun onLoadResource(view: WebView, url: String) {
        super.onLoadResource(view, url)

        // 桌面模式视口：每文档只注入一次（v2.4.8 修正：原实现每资源注入一次，
        // 数百资源=数百次 JS 执行；且脚本无 null 守卫，meta 未解析时静默失败
        // 靠下一资源重试）。脚本内置 MutationObserver 自等 meta 出现。
        if (site.webapp?.isRequestDesktop == true && !viewportInjectedForCurrentDoc) {
            viewportInjectedForCurrentDoc = true
            view.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
        }
        // visibilitychange 拦截不在此注入：onPageFinished 已按文档一次性注册，
        // 逐资源重复注入只会无限累积死监听器（v2.4.8 移除）
    }

    override fun shouldOverrideUrlLoading(
        view: WebView,
        request: WebResourceRequest
    ): Boolean {
        site.refreshDarkModeOnMainThread()
        val url = request.url.toString()

        if (url.startsWith("tel:")) {
            val intent = Intent(Intent.ACTION_DIAL, url.toUri())
            site.siteContext.startActivity(intent)
            return true
        }
        if (url.startsWith("mailto:")) {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
            site.siteContext.startActivity(intent)
            return true
        }

        // 错误页重试：重新加载失败时的原地址（恢复用户 textZoom）。
        // 探针 2s 冷却：加载中页面仍在错误页，连点只产生重复记录——
        // 合并连点（重试动作本身每次都执行，仅打点降频）
        if (url.startsWith(RETRY_URL)) {
            val now = System.currentTimeMillis()
            if (now - lastRetryProbeAt > 2_000) {
                lastRetryProbeAt = now
                ErrorReporter.probe(site.siteContext, "PageLoad", "retry_clicked",
                    fields = mapOf("target" to site.retryUrl))
            }
            if (site.retryUrl.isNotEmpty()) {
                val webapp = site.webapp
                if (webapp != null) view.settings.textZoom = webapp.textZoom
                view.loadUrl(site.retryUrl)
            }
            return true
        }

        // 错误页「授予本地网络权限」按钮（Android 17 LNA）：交宿主环境发起
        // 运行时请求——授权是应用级状态，宿主授予后矩阵格重试即通
        if (url == LocalNetworkAccessManager.GRANT_URL) {
            site.onLocalNetworkGrantRequested()
            return true
        }

        // 非 http/https 协议（tbopen://、weixin:// 等 App 唤起协议）：
        // 交给系统处理（可唤起对应 App），避免 ERR_UNKNOWN_URL_SCHEME 错误页
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, url.toUri())
                site.siteContext.startActivity(intent)
            } catch (e: Exception) {
                // 无对应 App：留在当前页不崩溃
            }
            return true
        }

        val webapp = site.webapp ?: return false

        if (webapp.isOpenUrlExternal) {
            val baseUrl = webapp.baseUrl
            val uri = baseUrl.toUri()
            val baseHost = uri.host
            if (!url.contains(baseHost!!)) {
                view.context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                return true
            }
        }
        site.loadSiteUrl(view, url)
        return true
    }

    companion object {
        /** 错误页「重试一次」按钮的拦截地址（HTML retry() 发起，见 RETRY_URL 判定） */
        const val RETRY_URL = "webnative://retry"

        /**
         * 桌面模式视口脚本（每文档注入一次）：meta 未解析时由 MutationObserver
         * 等其出现再应用（原实现无守卫靠逐资源重试）；resize 重算覆盖旋转场景。
         */
        private val DESKTOP_VIEWPORT_JS = """
            (function(){
            var done=false;
            function apply(){
              if(done)return;
              var m=document.querySelector('meta[name="viewport"]');
              if(!m)return;
              done=true;
              if(document.documentElement.clientWidth<1200){
                m.setAttribute('content','width=1200px, initial-scale='+(document.documentElement.clientWidth/1200));
              }
            }
            apply();
            if(!done){
              try{
                new MutationObserver(function(){apply();}).observe(
                  document.documentElement,{childList:true,subtree:true,attributes:true});
              }catch(e){}
            }
            window.addEventListener('resize',function(){done=false;apply();});
            })()
        """.trimIndent()
    }
}

/**
 * 宿主 WebViewActivity 的站点客户端：崩溃处置=提示用户并关闭当前页面。
 * 行为与抽取前 CustomBrowser 逐行一致（QA 基类抽取唯一子类分歧点）。
 */
internal class CustomBrowser(
    private val host: WebViewActivity
) : SiteWebViewClient(host) {

    override fun onRenderCrashCleanup(view: WebView): Boolean {
        host.runOnUiThread {
            NotificationUtils.showInfoSnackbar(
                host,
                host.getString(R.string.render_process_gone),
                Snackbar.LENGTH_LONG
            )
            host.finish()
        }
        return true // 已处理，阻止系统终止应用
    }
}
