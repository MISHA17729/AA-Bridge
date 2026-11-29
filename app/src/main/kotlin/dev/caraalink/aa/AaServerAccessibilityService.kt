package dev.caraalink.aa

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.caraalink.MainActivity

/**
 * Deterministic state-machine automation for toggling Android Auto's head unit
 * server ("Вкл. сервер головного устр-ва" / "Остановить сервер головного устр-ва")
 * plus car-to-phone touch/swipe forwarding in Screen Mirror mode.
 *
 * Unlike blind click-and-pray scripts, this verifies port 5277 after clicking
 * and falls back to a physical gesture tap on the menu item's exact screen
 * bounds if ACTION_CLICK is ignored by Samsung One UI / Android Auto.
 */
class AaServerAccessibilityService : AccessibilityService() {

    enum class Action { START, STOP }

    private enum class Phase { IDLE, WAITING_FOR_AA, WAITING_FOR_MENU, VERIFYING }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var phase: Phase = Phase.IDLE
    private var earliestStepMs = 0L
    private var lastOverflowTapMs = 0L
    private var lastItemTapMs = 0L
    private var itemTapAttempts = 0
    private var verifyCheckInFlight = false

    // Mirror-mode touch state
    private var touchPath: Path? = null
    private var touchDownAtMs = 0L
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchLastX = 0f
    private var touchLastY = 0f
    private var touchMoved = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (pendingAction == null) {
                phase = Phase.IDLE
                return
            }
            if (SystemClock.elapsedRealtime() > pendingDeadlineMs) {
                Log.w(TAG, "Server toggle timed out in phase=$phase")
                abortAndReturnIfNeeded()
                return
            }
            stepStateMachine()
            if (pendingAction != null) {
                mainHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")
        if (pendingAction != null) {
            startMachine()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        mainHandler.removeCallbacks(tickRunnable)
        phase = Phase.IDLE
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        mainHandler.removeCallbacks(tickRunnable)
        phase = Phase.IDLE
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (pendingAction == null) return
        if (SystemClock.elapsedRealtime() < earliestStepMs) return
        stepStateMachine()
    }

    override fun onInterrupt() {
        clearPending()
        phase = Phase.IDLE
        mainHandler.removeCallbacks(tickRunnable)
    }

    internal fun startMachine() {
        mainHandler.post {
            phase = Phase.WAITING_FOR_AA
            val now = SystemClock.elapsedRealtime()
            earliestStepMs = now + INITIAL_SETTLE_MS
            lastOverflowTapMs = 0L
            lastItemTapMs = 0L
            itemTapAttempts = 0
            verifyCheckInFlight = false
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.postDelayed(tickRunnable, INITIAL_SETTLE_MS)
        }
    }

    private fun stepStateMachine() {
        val action = pendingAction ?: return
        val now = SystemClock.elapsedRealtime()
        if (now < earliestStepMs) return
        if (now > pendingDeadlineMs) {
            Log.w(TAG, "Timed out waiting for $action (phase=$phase)")
            abortAndReturnIfNeeded()
            return
        }

        val roots = collectRoots()
        if (roots.isEmpty()) return

        // Always check if the target menu item is currently visible on screen.
        val targetNode = findMenuItem(roots, action)
        if (targetNode != null) {
            if (phase != Phase.VERIFYING || now - lastItemTapMs >= ITEM_RETRY_MS) {
                itemTapAttempts++
                lastItemTapMs = now
                phase = Phase.VERIFYING
                val clicked = if (itemTapAttempts == 1) {
                    clickNodeOrParent(targetNode)
                } else {
                    tapNodeBounds(targetNode) || clickNodeOrParent(targetNode)
                }
                Log.i(TAG, "Tapped menu item for $action (attempt=$itemTapAttempts, ok=$clicked)")
                scheduleVerifyPort(action, delayMs = 450L)
            }
            return
        }

        // If the opposite menu item is visible, the server is already in the desired state.
        val opposite = if (action == Action.START) Action.STOP else Action.START
        if (findMenuItem(roots, opposite) != null) {
            Log.i(TAG, "Opposite menu item visible -- server already in desired state for $action")
            performGlobalAction(GLOBAL_ACTION_BACK)
            completeSuccess(action)
            return
        }

        // If we already tapped the item and the popup closed, verify port 5277 instead of re-opening ⋮ immediately.
        if (phase == Phase.VERIFYING) {
            if (!verifyCheckInFlight && now - lastItemTapMs >= 600L) {
                scheduleVerifyPort(action, delayMs = 0L)
            }
            // If after 2.2s port still hasn't flipped, reopen ⋮ and try again.
            if (now - lastItemTapMs >= 2_200L) {
                phase = Phase.WAITING_FOR_AA
                lastOverflowTapMs = 0L
            }
            return
        }

        // Only look for ⋮ inside Android Auto's own window.
        val aaRoots = roots.filter { it.packageName?.toString() == ANDROID_AUTO_PACKAGE }
        if (aaRoots.isEmpty()) return

        if (now - lastOverflowTapMs >= OVERFLOW_RETRY_MS) {
            val overflow = findOverflowNode(aaRoots) ?: findTopRightOverflowFallback(aaRoots)
            if (overflow != null) {
                val tapped = clickNodeOrParent(overflow) || tapNodeBounds(overflow)
                if (tapped) {
                    lastOverflowTapMs = now
                    phase = Phase.WAITING_FOR_MENU
                    Log.i(TAG, "Tapped Android Auto overflow menu (⋮)")
                }
            }
        }
    }

    private fun scheduleVerifyPort(action: Action, delayMs: Long) {
        if (verifyCheckInFlight) return
        verifyCheckInFlight = true
        mainHandler.postDelayed({
            Thread({
                val running = AndroidAutoServer.isRunning()
                val desiredReached = (action == Action.START && running) || (action == Action.STOP && !running)
                mainHandler.post {
                    verifyCheckInFlight = false
                    if (pendingAction != action) return@post
                    if (desiredReached) {
                        Log.i(TAG, "Verified port 5277 matches $action (running=$running)")
                        completeSuccess(action)
                    } else {
                        Log.i(TAG, "Port 5277 not yet matching $action (running=$running)")
                    }
                }
            }, "aa-a11y-verify").start()
        }, delayMs)
    }

    private fun completeSuccess(action: Action) {
        val returnToApp = pendingReturnToApp
        clearPending()
        phase = Phase.IDLE
        mainHandler.removeCallbacks(tickRunnable)
        if (action == Action.START) {
            ServerIdleTimer.arm(applicationContext)
        } else {
            ServerIdleTimer.cancel(applicationContext)
        }
        if (returnToApp) {
            returnToGeelyLink()
        }
    }

    private fun abortAndReturnIfNeeded() {
        val returnToApp = pendingReturnToApp
        clearPending()
        phase = Phase.IDLE
        mainHandler.removeCallbacks(tickRunnable)
        if (returnToApp) {
            returnToGeelyLink()
        }
    }

    private fun returnToGeelyLink() {
        mainHandler.postDelayed({
            val intent = Intent(applicationContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            runCatching { startActivity(intent) }
            // Fallback if Android 14–17 BAL blocks startActivity: pop Android Auto Settings via Back.
            mainHandler.postDelayed({
                val activePkg = rootInActiveWindow?.packageName?.toString()
                if (activePkg == ANDROID_AUTO_PACKAGE) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }, 350L)
        }, RETURN_DELAY_MS)
    }

    private fun tapNodeBounds(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty || rect.centerX() <= 0 || rect.centerY() <= 0) return false
        val path = Path().apply { moveTo(rect.centerX().toFloat(), rect.centerY().toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        runCatching {
            windows?.forEach { window ->
                window.root?.let { root ->
                    if (result.none { it == root }) result.add(root)
                }
            }
        }
        rootInActiveWindow?.let { active ->
            if (result.none { it == active }) result.add(active)
        }
        return result
    }

    private fun findMenuItem(roots: List<AccessibilityNodeInfo>, action: Action): AccessibilityNodeInfo? {
        for (root in roots) {
            val found = findMenuItemRecursive(root, action)
            if (found != null) return found
        }
        return null
    }

    private fun findMenuItemRecursive(node: AccessibilityNodeInfo, action: Action): AccessibilityNodeInfo? {
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim()?.lowercase()
            if (text != null && matchesActionLabel(text, action)) return node
            val desc = node.contentDescription?.toString()?.trim()?.lowercase()
            if (desc != null && matchesActionLabel(desc, action)) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findMenuItemRecursive(child, action)
            if (found != null) return found
        }
        return null
    }

    private fun matchesActionLabel(text: String, action: Action): Boolean = when (action) {
        Action.START -> text == "вкл. сервер головного устр-ва" || (
            !text.contains("выкл") && !text.contains("останов") &&
                (text.contains("вкл") || text.contains("запуск") || text.contains("запусти") || text.contains("старт")) &&
                text.contains("сервер")
            ) || (text.contains("start") && text.contains("head unit server"))
        Action.STOP -> (
            (text.contains("останов") || text.contains("выкл") || text.contains("откл") || text.contains("стоп")) &&
                text.contains("сервер")
            ) || (text.contains("stop") && text.contains("head unit server"))
    }

    private fun findOverflowNode(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        for (root in roots) {
            val found = findOverflowRecursive(root)
            if (found != null) return found
        }
        return null
    }

    private fun findOverflowRecursive(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isVisibleToUser) {
            val desc = node.contentDescription?.toString()?.trim()?.lowercase()
            if (desc != null && OVERFLOW_DESCRIPTIONS.any { desc.contains(it) }) return node
            val cls = node.className?.toString() ?: ""
            if (cls.contains("OverflowMenuButton", ignoreCase = true)) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findOverflowRecursive(child)
            if (found != null) return found
        }
        return null
    }

    private fun findTopRightOverflowFallback(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val maxTop = (dm.heightPixels * 0.20f).toInt()
        val minLeft = (dm.widthPixels * 0.72f).toInt()
        val maxWidth = (dm.widthPixels * 0.28f).toInt()
        var best: AccessibilityNodeInfo? = null
        var bestRight = -1

        fun scan(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val cls = node.className?.toString() ?: ""
                val looksLikeIcon = cls.contains("Image", ignoreCase = true) ||
                    cls.contains("Button", ignoreCase = true) ||
                    cls.contains("ActionMenu", ignoreCase = true)
                if (node.isClickable && looksLikeIcon &&
                    rect.top in 0..maxTop &&
                    rect.left >= minLeft &&
                    rect.width() in 1..maxWidth &&
                    rect.height() in 1..maxTop
                ) {
                    if (rect.right > bestRight) {
                        bestRight = rect.right
                        best = node
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child)
            }
        }

        for (root in roots) {
            scan(root)
        }
        return best
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // --- Mirror-mode car touch forwarding ---

    internal fun handleCarTouch(action: Int, x: Float, y: Float) {
        mainHandler.post {
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    touchPath = Path().apply { moveTo(x, y) }
                    touchDownAtMs = SystemClock.uptimeMillis()
                    touchDownX = x
                    touchDownY = y
                    touchLastX = x
                    touchLastY = y
                    touchMoved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val path = touchPath ?: return@post
                    if (kotlin.math.abs(x - touchLastX) >= 4f || kotlin.math.abs(y - touchLastY) >= 4f) {
                        path.lineTo(x, y)
                        touchLastX = x
                        touchLastY = y
                        if (kotlin.math.abs(x - touchDownX) >= 8f || kotlin.math.abs(y - touchDownY) >= 8f) {
                            touchMoved = true
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val path = touchPath ?: return@post
                    touchPath = null
                    val finalPath = if (touchMoved) {
                        if (kotlin.math.abs(x - touchLastX) >= 1f || kotlin.math.abs(y - touchLastY) >= 1f) {
                            path.lineTo(x, y)
                        }
                        path
                    } else {
                        Path().apply { moveTo(touchDownX, touchDownY) }
                    }
                    val elapsed = SystemClock.uptimeMillis() - touchDownAtMs
                    val duration = if (touchMoved) elapsed.coerceIn(60L, 500L) else elapsed.coerceIn(40L, 250L)
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(finalPath, 0L, duration))
                        .build()
                    val ok = runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
                    if (!ok) Log.w(TAG, "dispatchGesture returned false (moved=$touchMoved at $x,$y)")
                }
                MotionEvent.ACTION_CANCEL -> {
                    touchPath = null
                    touchMoved = false
                }
            }
        }
    }

    companion object {
        private const val TAG = "AaServerA11y"
        private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"
        private const val ACTION_TIMEOUT_MS = 14_000L
        private const val INITIAL_SETTLE_MS = 450L
        private const val POLL_INTERVAL_MS = 350L
        private const val OVERFLOW_RETRY_MS = 2_200L
        private const val ITEM_RETRY_MS = 1_100L
        private const val RETURN_DELAY_MS = 350L

        private val OVERFLOW_DESCRIPTIONS = listOf(
            "другие параметры",
            "дополнительные параметры",
            "дополнительные функции",
            "ещё",
            "еще",
            "more options",
            "overflow",
        )

        @Volatile private var instance: AaServerAccessibilityService? = null
        @Volatile private var pendingAction: Action? = null
        @Volatile private var pendingReturnToApp: Boolean = true
        @Volatile private var pendingDeadlineMs: Long = 0L

        fun isBusy(): Boolean = pendingAction != null && SystemClock.elapsedRealtime() <= pendingDeadlineMs

        private fun clearPending() {
            pendingAction = null
            pendingReturnToApp = true
            pendingDeadlineMs = 0L
        }

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expected = ComponentName(context, AaServerAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                val item = ComponentName.unflattenFromString(splitter.next())
                if (item != null && item == expected) return true
            }
            return false
        }

        fun openAccessibilitySettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }

        fun requestAction(
            context: Context,
            action: Action,
            returnToApp: Boolean = true,
        ): Boolean {
            if (!isServiceEnabled(context)) return false
            if (isBusy()) return true
            pendingAction = action
            pendingReturnToApp = returnToApp
            pendingDeadlineMs = SystemClock.elapsedRealtime() + ACTION_TIMEOUT_MS
            instance?.startMachine()
            val opened = AndroidAutoServer.openSettings(context)
            if (!opened) clearPending()
            return opened
        }

        fun canDispatchGestures(context: Context): Boolean {
            val svc = instance ?: return false
            val caps = svc.serviceInfo?.capabilities ?: 0
            return (caps and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        }

        fun performSystemBack() {
            instance?.let { svc -> svc.mainHandler.post { svc.performGlobalAction(GLOBAL_ACTION_BACK) } }
        }

        fun performSystemHome() {
            instance?.let { svc -> svc.mainHandler.post { svc.performGlobalAction(GLOBAL_ACTION_HOME) } }
        }

        fun dispatchTouch(action: Int, phoneX: Float, phoneY: Float) {
            instance?.handleCarTouch(action, phoneX, phoneY)
        }
    }
}
