package com.paa.assistant.services

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.paa.assistant.core.flows.FlowSafety
import com.paa.assistant.core.flows.ScreenDriver
import com.paa.assistant.core.flows.ScreenNode

/**
 * [ScreenDriver] backed by an accessibility service (P3-T2). Each [root] call takes a bounded snapshot of the active
 * window; actions go to the node the snapshot came from. Never reads or logs text beyond what the flow engine
 * matches. Must run off the main thread ([sleep] blocks).
 *
 * Note: the service only sees the packages listed in accessibility_service_config.xml (chat apps today), so a
 * shopping app has to be added there (owner's decision) before a flow can see its screen.
 */
class AccessibilityScreenDriver(private val service: AccessibilityService) : ScreenDriver {

    private class A11yNode(
        val info: AccessibilityNodeInfo,
        override val parent: A11yNode?,
    ) : ScreenNode {
        override val viewId: String? = info.viewIdResourceName
        override val text: String? = info.text?.toString()
        override val desc: String? = info.contentDescription?.toString()
        override val clickable: Boolean = info.isClickable
        val editable: Boolean = info.isEditable
        val scrollable: Boolean = info.isScrollable
        override val children = mutableListOf<A11yNode>()
    }

    override fun screenOn(): Boolean =
        (service.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true

    override fun foregroundPackage(): String? = try {
        service.rootInActiveWindow?.packageName?.toString()
    } catch (e: Exception) { null }

    override fun root(): ScreenNode? {
        val top = try { service.rootInActiveWindow } catch (e: Exception) { null } ?: return null
        var count = 0
        fun build(info: AccessibilityNodeInfo, parent: A11yNode?, depth: Int): A11yNode {
            val n = A11yNode(info, parent)
            count++
            if (depth < MAX_DEPTH) {
                for (i in 0 until info.childCount) {
                    if (count >= MAX_NODES) break
                    val c = try { info.getChild(i) } catch (e: Exception) { null } ?: continue
                    n.children += build(c, n, depth + 1)
                }
            }
            return n
        }
        return build(top, null, 0)
    }

    override fun launch(packageName: String): Boolean {
        if (packageName in FlowSafety.NEVER_DRIVE) return false
        val intent = service.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return try {
            service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) { false }
    }

    override fun tap(node: ScreenNode): Boolean {
        val n = node as? A11yNode ?: return false
        if (!n.clickable) return false // the engine passes FlowSafety.clickTarget(...)
        return try { n.info.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (e: Exception) { false }
    }

    override fun setText(node: ScreenNode, text: String): Boolean {
        val n = node as? A11yNode ?: return false
        if (!n.editable || n.info.isPassword) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return try { n.info.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } catch (e: Exception) { false }
    }

    override fun submit(node: ScreenNode): Boolean {
        val n = node as? A11yNode ?: return false
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        return try {
            n.info.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } catch (e: Exception) { false }
    }

    override fun scroll(node: ScreenNode?, forward: Boolean): Boolean {
        val target = (node as? A11yNode)?.let { firstScrollableUp(it) } ?: (root() as? A11yNode)?.let { firstScrollable(it) }
            ?: return false
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return try { target.info.performAction(action) } catch (e: Exception) { false }
    }

    override fun back(): Boolean = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    override fun nowMs(): Long = SystemClock.uptimeMillis()

    override fun sleep(ms: Long) = Thread.sleep(ms)

    private fun firstScrollableUp(n: A11yNode): A11yNode? {
        var cur: A11yNode? = n
        while (cur != null) { if (cur.scrollable) return cur; cur = cur.parent }
        return null
    }

    private fun firstScrollable(n: A11yNode): A11yNode? {
        if (n.scrollable) return n
        for (c in n.children) firstScrollable(c)?.let { return it }
        return null
    }

    private companion object {
        const val MAX_NODES = 5_000
        const val MAX_DEPTH = 60
    }
}
