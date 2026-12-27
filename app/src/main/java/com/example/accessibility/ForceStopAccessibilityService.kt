package com.example.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.data.SafetyWhitelist

/**
 * Automates Android TV / Google TV Force Stop sequence:
 * App Info -> Force stop -> OK -> Back
 * strictly respecting [SafetyWhitelist].
 */
class ForceStopAccessibilityService : AccessibilityService() {

    private enum class Step {
        IDLE,
        WAITING_APP_INFO,
        WAITING_CONFIRM_DIALOG,
        NAVIGATING_BACK
    }

    private val handler = Handler(Looper.getMainLooper())
    private var currentStep: Step = Step.IDLE
    private var activePackage: String? = null
    private var stepEnteredAtMs: Long = 0L

    private val watchdogRunnable = Runnable {
        if (currentStep != Step.IDLE) {
            finishCurrentAndAdvance(issueBack = currentStep != Step.NAVIGATING_BACK)
        }
    }

    private val advanceRunnable = Runnable {
        processNextPackage()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ForceStopQueue.attachService {
            handler.post {
                if (currentStep == Step.IDLE) {
                    processNextPackage()
                }
            }
        }
        if (currentStep == Step.IDLE) {
            processNextPackage()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (currentStep == Step.IDLE || activePackage == null) return
        val pkgName = event?.packageName?.toString()
        if (pkgName != null && pkgName !in SETTINGS_PACKAGES) {
            return
        }

        val root = rootInActiveWindow ?: return
        val now = System.currentTimeMillis()

        when (currentStep) {
            Step.WAITING_APP_INFO -> {
                val forceStopTarget = findForceStopNode(root)
                if (forceStopTarget != null) {
                    val clickable = findClickableAncestorOrSelf(forceStopTarget)
                    val enabled = forceStopTarget.isEnabled && (clickable?.isEnabled != false)
                    if (!enabled) {
                        // App is already stopped; skip dialog and return cleanly
                        finishCurrentAndAdvance(issueBack = true)
                    } else if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        transitionTo(Step.WAITING_CONFIRM_DIALOG)
                    }
                }
            }

            Step.WAITING_CONFIRM_DIALOG -> {
                // Brief guard to avoid re-reading App Info before dialog mounts
                if (now - stepEnteredAtMs < 140L) return

                val confirmNode = findConfirmDialogButton(root)
                if (confirmNode != null) {
                    val clickable = findClickableAncestorOrSelf(confirmNode)
                    if (clickable != null && clickable.isEnabled &&
                        clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    ) {
                        activePackage?.let { ForceStopQueue.markCompleted(it) }
                        finishCurrentAndAdvance(issueBack = true)
                    }
                }
            }

            Step.NAVIGATING_BACK, Step.IDLE -> Unit
        }
    }

    override fun onInterrupt() {
        handler.removeCallbacksAndMessages(null)
        currentStep = Step.IDLE
        activePackage = null
        ForceStopQueue.markIdle()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        ForceStopQueue.detachService()
        ForceStopQueue.markIdle()
        super.onDestroy()
    }

    private fun processNextPackage() {
        handler.removeCallbacks(watchdogRunnable)
        val next = ForceStopQueue.pollNext(this)
        if (next == null) {
            activePackage = null
            currentStep = Step.IDLE
            ForceStopQueue.markIdle()
            return
        }

        val dynamicProtected = SafetyWhitelist.collectDynamicProtectedPackages(this)
        if (SafetyWhitelist.isProtected(next, packageName, dynamicProtected)) {
            processNextPackage()
            return
        }

        activePackage = next
        if (ForceStopQueue.openAppInfo(this, next)) {
            transitionTo(Step.WAITING_APP_INFO)
        } else {
            processNextPackage()
        }
    }

    private fun transitionTo(step: Step) {
        currentStep = step
        stepEnteredAtMs = System.currentTimeMillis()
        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, STEP_TIMEOUT_MS)
    }

    private fun finishCurrentAndAdvance(issueBack: Boolean) {
        handler.removeCallbacks(watchdogRunnable)
        currentStep = Step.NAVIGATING_BACK
        if (issueBack) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        activePackage = null
        handler.removeCallbacks(advanceRunnable)
        handler.postDelayed(advanceRunnable, NEXT_ITEM_DELAY_MS)
    }

    private fun findForceStopNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (id in FORCE_STOP_VIEW_IDS) {
            val byId = root.findAccessibilityNodeInfosByViewId(id)
            if (!byId.isNullOrEmpty()) {
                return byId.first()
            }
        }
        for (label in FORCE_STOP_TEXTS) {
            val matches = root.findAccessibilityNodeInfosByText(label)
            val exact = matches?.firstOrNull { node ->
                node.text?.toString()?.trim()?.equals(label, ignoreCase = true) == true
            }
            if (exact != null) return exact
        }
        return null
    }

    private fun findConfirmDialogButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // 1. Standard Android AlertDialog positive button
        val button1 = root.findAccessibilityNodeInfosByViewId("android:id/button1")
        if (!button1.isNullOrEmpty()) {
            return button1.first()
        }

        // 2. Look for explicit "OK" button on confirmation dialog / Leanback GuidedActions
        for (okLabel in CONFIRM_OK_TEXTS) {
            val matches = root.findAccessibilityNodeInfosByText(okLabel)
            val exact = matches?.firstOrNull { node ->
                node.text?.toString()?.trim()?.equals(okLabel, ignoreCase = true) == true
            }
            if (exact != null) return exact
        }

        // 3. Some TV Settings builds label the confirm button "Force stop" inside the dialog
        val isConfirmPromptVisible = CONFIRM_PROMPT_SNIPPETS.any { snippet ->
            !root.findAccessibilityNodeInfosByText(snippet).isNullOrEmpty()
        }
        if (isConfirmPromptVisible) {
            val matches = root.findAccessibilityNodeInfosByText("Force stop")
            val dialogAction = matches?.lastOrNull { node ->
                node.text?.toString()?.trim()?.equals("Force stop", ignoreCase = true) == true &&
                    findClickableAncestorOrSelf(node)?.isEnabled == true
            }
            if (dialogAction != null) return dialogAction
        }

        return null
    }

    private fun findClickableAncestorOrSelf(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return node
    }

    companion object {
        private const val STEP_TIMEOUT_MS = 2600L
        private const val NEXT_ITEM_DELAY_MS = 280L

        private val SETTINGS_PACKAGES = setOf(
            "com.android.tv.settings",
            "com.android.settings"
        )

        private val FORCE_STOP_VIEW_IDS = listOf(
            "com.android.settings:id/force_stop_button",
            "com.android.tv.settings:id/force_stop_button"
        )

        private val FORCE_STOP_TEXTS = listOf(
            "Force stop",
            "Force Stop"
        )

        private val CONFIRM_OK_TEXTS = listOf(
            "OK",
            "Confirm"
        )

        private val CONFIRM_PROMPT_SNIPPETS = listOf(
            "misbehave",
            "Force stop?",
            "If you force stop"
        )
    }
}
