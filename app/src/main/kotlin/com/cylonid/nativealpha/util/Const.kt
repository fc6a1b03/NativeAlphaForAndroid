package com.cylonid.nativealpha.util

/**
 * 全局常量。
 * Java 调用方以 Const.XXX 静态字段访问（const val 编译为 public static final，互操作无损）。
 */
object Const {
    const val DESKTOP_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:137.0) Gecko/20100101 Firefox/137.0"

    const val INTENT_WEBAPPID = "webappID"
    const val INTENT_TAB_INDEX = "tabIndex"
    const val INTENT_BACKUP_RESTORED = "backup_restored"
    const val INTENT_WEBAPP_CHANGED = "webapp_changed"
    const val INTENT_REFRESH_NEW_THEME = "theme_changed"
    /** 扫码临时浏览：携带原始 URL 直接进页面（不注册站点，ID 恒为负） */
    const val INTENT_RAW_URL = "raw_url"
    /** 域名路由（默认浏览器接管）：在已注册 WebApp 内打开具体链接
     *  （非 baseUrl——点具体文章开具体文章）。仅本装配生效，重进无此
     *  extra 时回落 baseUrl */
    const val INTENT_OVERRIDE_URL = "override_url"

    /** 应用内错误页地址前缀（共享：PageChrome 构造 URL / BrowserClient
     *  page_nav 探针跳过判定——错误页是壳内确定性导航，非站点行为） */
    const val ERROR_SITE_URL_PREFIX = "file:///android_asset/errorSite/"


    // ===== 应用错误日志 =====
    /** 应用错误日志保留窗口（天）：超龄清理 + 导出/崩溃提示过滤统一口径 */
    const val APP_ERROR_DAYS = 3
    /** 应用错误日志/页面错误上限（条，超出先丢最旧探针 INFO 再丢最旧——
     *  v2.4.8 由 200 提至 500：200 条在多会话探针场景会把崩溃/错误的
     *  现场挤出 3 天保留窗口） */
    const val ERROR_LOG_LIMIT = 500

    // ===== 组合快捷键 =====
    /** 每 WebApp 最大快捷键数（防冗余） */
    const val MAX_KEY_SHORTCUTS = 5

    // ===== 统计 =====
    /** 白屏检测超时（20s 进度无推进判定白屏） */
    const val BLANK_SCREEN_TIMEOUT_MS = 20_000

    // ===== 关于 =====
    /** 项目源码仓库主页（应用内「关于」入口；更新检查仓库身份见 UpdateChecker.REPO） */
    const val GITHUB_REPO_URL = "https://github.com/fc6a1b03/NativeAlphaForAndroid"
}
