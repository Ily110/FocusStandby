package com.focusstandby

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.example.R
import java.lang.ref.WeakReference
import java.util.Locale

class FocusAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var cachedAllowedApps: Set<String> = emptySet()
    private var lastAllowedRefreshRealtime = 0L

    private var lastHomeActionRealtime = 0L
    private var lastShortsBackRealtime = 0L
    private var lastAdultBlockRealtime = 0L
    private var lastUninstallGuardRealtime = 0L
    private var lastToastRealtime = 0L

    private var currentForegroundPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        refreshAllowedAppsCache(force = true)
    }

    override fun onDestroy() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // Adult Website Block & Uninstall Protection stay STRICTLY ENFORCED even during Emergency Pass!
        val adultBlockOn = FocusConfig.isAdultBlockEnabled(this)
        val uninstallGuardOn = FocusConfig.isUninstallProtectionEnabled(this)
        val appOrSessionBlocking = FocusConfig.isEffectiveBlockingActive(this)

        if (!appOrSessionBlocking && !adultBlockOn && !uninstallGuardOn) return

        val eventPackage = event.packageName?.toString()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !eventPackage.isNullOrBlank()) {
            currentForegroundPackage = eventPackage
        }

        val activePkg = eventPackage ?: currentForegroundPackage ?: return

        // 1. Disable App Uninstall & Device Admin deactivation guard (always enforced when ON)
        if (uninstallGuardOn && activePkg in SETTINGS_AND_INSTALLER_PACKAGES) {
            if (checkAndBlockUninstallBypass()) return
        }

        // 2. Adult Website Block (always enforced 24/7, even during Emergency Pass)
        if (adultBlockOn && activePkg in MONITORED_BROWSER_PACKAGES) {
            if (checkAndBlockAdultBrowserContent(activePkg)) return
        }

        // 3. App Lock / active session blocking & break-aware YouTube Shorts filter
        // Automatically paused while isEmergencyPassActive == true!
        if (!appOrSessionBlocking) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                handleWindowStateChanged(activePkg)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (activePkg == FocusConfig.YOUTUBE_PACKAGE) {
                    checkAndBlockYouTubeShorts(forceCheck = false)
                }
            }
        }
    }

    override fun onInterrupt() {
        // No continuous feedback streams to interrupt.
    }

    private fun handleWindowStateChanged(pkg: String) {
        refreshAllowedAppsCache(force = false)

        if (pkg == FocusConfig.YOUTUBE_PACKAGE) {
            checkAndBlockYouTubeShorts(forceCheck = false)
            return
        }

        if (pkg !in cachedAllowedApps) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastHomeActionRealtime >= HOME_ACTION_COOLDOWN_MS) {
                lastHomeActionRealtime = now
                performGlobalAction(GLOBAL_ACTION_HOME)
                showThrottledToast(R.string.app_blocked_toast)
            }
        }
    }

    private fun enforceLockNowInternal() {
        if (!FocusConfig.isEffectiveBlockingActive(this)) return
        refreshAllowedAppsCache(force = true)

        val root = safeRootInActiveWindow()
        val pkg = try {
            root?.packageName?.toString() ?: currentForegroundPackage
        } finally {
            if (root != null) recycleNodeCompat(root)
        } ?: return

        if (pkg == FocusConfig.YOUTUBE_PACKAGE) {
            checkAndBlockYouTubeShorts(forceCheck = true)
            return
        }
        if (pkg !in cachedAllowedApps) {
            lastHomeActionRealtime = SystemClock.elapsedRealtime()
            performGlobalAction(GLOBAL_ACTION_HOME)
            showThrottledToast(R.string.app_blocked_toast)
        }
    }

    private fun checkAndBlockYouTubeShorts(forceCheck: Boolean) {
        if (!FocusConfig.isYouTubeShortsBlockingActive(this)) return

        val now = SystemClock.elapsedRealtime()
        if (!forceCheck && now - lastShortsBackRealtime < SHORTS_BACK_COOLDOWN_MS) return

        val root = safeRootInActiveWindow() ?: return
        try {
            if (root.packageName?.toString() != FocusConfig.YOUTUBE_PACKAGE) return
            val shortsDetected = containsViewId(root, SHORTS_WATCH_ROOT_ID) ||
                containsViewId(root, SHORTS_REEL_RECYCLER_ID)
            if (shortsDetected) {
                lastShortsBackRealtime = now
                performGlobalAction(GLOBAL_ACTION_BACK)
                showThrottledToast(R.string.shorts_blocked_toast)
            }
        } finally {
            recycleNodeCompat(root)
        }
    }

    private fun checkAndBlockAdultBrowserContent(browserPkg: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAdultBlockRealtime < ADULT_BLOCK_COOLDOWN_MS) return false

        val root = safeRootInActiveWindow() ?: return false
        try {
            val rootPkg = root.packageName?.toString()
            if (rootPkg != null && rootPkg !in MONITORED_BROWSER_PACKAGES) return false

            val candidates = mutableListOf<String>()

            for (suffix in BROWSER_URL_BAR_ID_SUFFIXES) {
                collectTextByViewId(root, "$browserPkg:id/$suffix", candidates)
            }
            collectTextByViewId(root, "com.android.chrome:id/url_bar", candidates)
            collectTextByViewId(root, "org.mozilla.firefox:id/mozac_browser_toolbar_url_view", candidates)
            collectTextByViewId(root, "com.sec.android.app.sbrowser:id/location_bar_edit_text", candidates)

            collectNodeTextsBounded(root, candidates, maxDepth = 6, maxNodes = 60)

            val matched = candidates.any(::containsBlockedAdultTerm)
            if (matched) {
                lastAdultBlockRealtime = now
                performGlobalAction(GLOBAL_ACTION_BACK)
                mainHandler.postDelayed({
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }, ADULT_HOME_DELAY_MS)
                showThrottledToast(R.string.adult_site_blocked_toast)
                return true
            }
            return false
        } finally {
            recycleNodeCompat(root)
        }
    }

    private fun containsBlockedAdultTerm(raw: String): Boolean {
        if (raw.isBlank() || raw.length < 3) return false
        val normalized = raw.lowercase(Locale.ROOT)
            .replace("https://", "")
            .replace("http://", "")
            .replace("www.", "")

        for (domain in ADULT_DOMAIN_BLOCKLIST) {
            if (normalized.contains(domain)) return true
        }
        for (keyword in ADULT_KEYWORD_BLOCKLIST) {
            if (keyword.contains(" ")) {
                if (normalized.contains(keyword)) return true
            } else {
                val regex = Regex("(^|[^a-z0-9])${Regex.escape(keyword)}([^a-z0-9]|$)")
                if (regex.containsMatchIn(normalized)) return true
            }
        }
        return false
    }

    private fun checkAndBlockUninstallBypass(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastUninstallGuardRealtime < UNINSTALL_GUARD_COOLDOWN_MS) return false

        val root = safeRootInActiveWindow() ?: return false
        try {
            val collected = mutableListOf<String>()
            collectNodeTextsBounded(root, collected, maxDepth = 8, maxNodes = 90)
            if (collected.isEmpty()) return false

            val combined = collected.joinToString(" ").lowercase(Locale.ROOT)

            val referencesThisApp = combined.contains("focusstandby") ||
                combined.contains("focus standby") ||
                combined.contains(packageName.lowercase(Locale.ROOT))

            if (!referencesThisApp) return false

            val isPermissionSetupScreen = (combined.contains("accessibility") || combined.contains("notification access")) &&
                !combined.contains("deactivate") &&
                !combined.contains("uninstall") &&
                !combined.contains("device admin")

            if (isPermissionSetupScreen) return false

            val isAdminDeactivation = combined.contains("deactivate") ||
                combined.contains("device admin") ||
                combined.contains("remove admin") ||
                combined.contains("disable admin")

            val isAppInfoOrUninstall = combined.contains("uninstall") ||
                combined.contains("app info") ||
                combined.contains("force stop") ||
                combined.contains("clear storage") ||
                combined.contains("do you want to uninstall") ||
                combined.contains("delete app")

            if (isAdminDeactivation || isAppInfoOrUninstall) {
                lastUninstallGuardRealtime = now
                performGlobalAction(GLOBAL_ACTION_BACK)
                showThrottledToast(R.string.uninstall_guard_toast)
                return true
            }
            return false
        } finally {
            recycleNodeCompat(root)
        }
    }

    private fun safeRootInActiveWindow(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (_: Exception) {
        null
    }

    private fun containsViewId(root: AccessibilityNodeInfo, viewId: String): Boolean {
        val matches = try {
            root.findAccessibilityNodeInfosByViewId(viewId)
        } catch (_: Exception) {
            null
        } ?: return false
        if (matches.isEmpty()) return false
        matches.forEach(::recycleNodeCompat)
        return true
    }

    private fun collectTextByViewId(
        root: AccessibilityNodeInfo,
        viewId: String,
        out: MutableList<String>
    ) {
        val matches = try {
            root.findAccessibilityNodeInfosByViewId(viewId)
        } catch (_: Exception) {
            null
        } ?: return

        for (node in matches) {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
            recycleNodeCompat(node)
        }
    }

    private fun collectNodeTextsBounded(
        root: AccessibilityNodeInfo,
        out: MutableList<String>,
        maxDepth: Int,
        maxNodes: Int
    ) {
        var visited = 0
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        val nodesToRecycle = mutableListOf<AccessibilityNodeInfo>()

        try {
            while (stack.isNotEmpty() && visited < maxNodes) {
                val (node, depth) = stack.removeLast()
                visited++

                node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
                node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)

                if (depth < maxDepth) {
                    val count = node.childCount
                    for (i in 0 until count) {
                        val child = try {
                            node.getChild(i)
                        } catch (_: Exception) {
                            null
                        } ?: continue
                        nodesToRecycle.add(child)
                        stack.addLast(child to (depth + 1))
                    }
                }
            }
        } finally {
            nodesToRecycle.forEach(::recycleNodeCompat)
        }
    }

    private fun recycleNodeCompat(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: IllegalStateException) {
                // Already recycled
            }
        }
    }

    private fun refreshAllowedAppsCache(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (force || cachedAllowedApps.isEmpty() || now - lastAllowedRefreshRealtime >= ALLOWED_CACHE_TTL_MS) {
            cachedAllowedApps = FocusConfig.getAllowedAppPackages(this)
            lastAllowedRefreshRealtime = now
        }
    }

    private fun showThrottledToast(resId: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToastRealtime < TOAST_COOLDOWN_MS) return
        lastToastRealtime = now
        mainHandler.post {
            Toast.makeText(applicationContext, resId, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<FocusAccessibilityService>? = null

        fun enforceShortsBlockNow() {
            val svc = instanceRef?.get() ?: return
            svc.mainHandler.post {
                svc.checkAndBlockYouTubeShorts(forceCheck = true)
            }
        }

        /**
         * Immediately kicks the user back to HOME if a 5-minute Emergency Pass expires while
         * they are inside a non-dock app (or out of Shorts during FOCUS).
         */
        fun enforceAppLockNow() {
            val svc = instanceRef?.get() ?: return
            svc.mainHandler.post {
                svc.enforceLockNowInternal()
            }
        }

        private const val SHORTS_WATCH_ROOT_ID =
            "com.google.android.youtube:id/reel_watch_fragment_root"
        private const val SHORTS_REEL_RECYCLER_ID =
            "com.google.android.youtube:id/reel_recycler"

        private const val ALLOWED_CACHE_TTL_MS = 3_000L
        private const val HOME_ACTION_COOLDOWN_MS = 450L
        private const val SHORTS_BACK_COOLDOWN_MS = 650L
        private const val ADULT_BLOCK_COOLDOWN_MS = 900L
        private const val ADULT_HOME_DELAY_MS = 140L
        private const val UNINSTALL_GUARD_COOLDOWN_MS = 600L
        private const val TOAST_COOLDOWN_MS = 2_500L

        private val MONITORED_BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            "com.sec.android.app.sbrowser",
            "com.brave.browser",
            "org.mozilla.firefox",
            "org.mozilla.firefox_beta",
            "org.mozilla.fenix",
            "com.microsoft.emmx",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.opera.gx"
        )

        private val BROWSER_URL_BAR_ID_SUFFIXES = listOf(
            "url_bar",
            "location_bar_edit_text",
            "mozac_browser_toolbar_url_view",
            "url_field",
            "omnibox_title_container",
            "location_bar"
        )

        private val SETTINGS_AND_INSTALLER_PACKAGES = setOf(
            "com.android.settings",
            "com.samsung.android.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.securitycenter",
            "com.coloros.safecenter",
            "com.oplus.safecenter"
        )

        private val ADULT_DOMAIN_BLOCKLIST = listOf(
            "pornhub",
            "xvideos",
            "xnxx",
            "xhamster",
            "redtube",
            "youporn",
            "tube8",
            "spankbang",
            "eporner",
            "chaturbate",
            "stripchat",
            "bongacams",
            "cam4",
            "livejasmin",
            "onlyfans",
            "fansly",
            "rule34",
            "nhentai",
            "hanime",
            "hentaihaven",
            "brazzers",
            "bangbros",
            "naughtyamerica",
            "realitykings",
            "tnaflix",
            "beeg.com",
            "youjizz",
            "fapello",
            "erome",
            "coomer.party",
            "kemono.party",
            "motherless",
            "sex.com",
            "porn.com",
            "hqporner",
            "sxyprn",
            "porntrex",
            "daftsex",
            "txxx",
            "vporn",
            "keezmovies",
            "nuvid",
            "gotporn",
            "xmoviesforyou",
            "javhd",
            "missav",
            "supjav"
        )

        private val ADULT_KEYWORD_BLOCKLIST = listOf(
            "porn",
            "porno",
            "pornography",
            "xxx",
            "nsfw",
            "hentai",
            "erotica",
            "camsoda",
            "hardcore sex",
            "free porn",
            "adult video",
            "adult videos",
            "live sex",
            "nude cams",
            "escort service",
            "blowjob",
            "handjob",
            "milf",
            "onlyfans"
        )
    }
}
