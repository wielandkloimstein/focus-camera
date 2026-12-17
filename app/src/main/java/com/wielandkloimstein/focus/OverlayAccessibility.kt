package com.wielandkloimstein.focus

import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

/**
 * ✅ 2026-12-09 18:58 (Review, Barrierefreiheit 2.3): Der Kamerabildschirm ist eine einzige gezeichnete Fläche. Damit TalkBack
 * ihn bedienen kann, meldet diese Klasse jedes Bedienelement als eigenes (virtuelles) Element mit Beschriftung, Zustand und
 * Aktionen: Auslöser, Zoom (Wischen in Schritten, Linsen als Aktionen), EV, Histogramm, AF-Lock, Vorschaubild, Einstellungen,
 * Sucher (Fokus auf die Mitte), Titelzeile (Zeit, ISO, Warnung, AF) und Meldungszeile. Ohne Bibliothek (nur Android-Framework).
 */
class OverlayAccessibility(private val host: View, private val source: Source) : AccessibilityNodeProvider() {

    /** Ein Bedienelement für TalkBack. rect in Pixeln der View. */
    class Item(
        val id: Int,
        val rect: RectF,
        val label: String,
        val state: String? = null,
        val className: String = "android.view.View",
        val clickable: Boolean = false,
        val checked: Boolean? = null,
        val scrollable: Boolean = false,
        val customActions: List<Pair<Int, String>> = emptyList()
    )

    interface Source {
        /** Elemente in der Reihenfolge, in der TalkBack sie vorliest (oben nach unten) */
        fun a11yItems(): List<Item>
        /** Aktion ausführen (AccessibilityNodeInfo.ACTION_… oder eigene Aktions-ID); Ergebnis: ausgeführt */
        fun a11yAction(id: Int, action: Int): Boolean
    }

    private val am = host.context.getSystemService(AccessibilityManager::class.java)
    private var focusedId = View.NO_ID
    private var hoveredId = View.NO_ID

    val enabled: Boolean get() = am?.isEnabled == true

    private fun item(id: Int) = source.a11yItems().firstOrNull { it.id == id }

    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
        if (virtualViewId == View.NO_ID) {
            val info = AccessibilityNodeInfo(host)
            host.onInitializeAccessibilityNodeInfo(info)
            for (it in source.a11yItems()) info.addChild(host, it.id)
            return info
        }
        val it = item(virtualViewId) ?: return null
        val info = AccessibilityNodeInfo(host, virtualViewId)
        info.packageName = host.context.packageName
        info.className = it.className
        info.contentDescription = it.label
        it.state?.let { s -> info.stateDescription = s }
        info.setParent(host)
        info.isEnabled = true
        info.isVisibleToUser = true
        info.isFocusable = true
        info.isImportantForAccessibility = true
        val loc = IntArray(2)
        host.getLocationOnScreen(loc)
        val r = Rect(it.rect.left.toInt(), it.rect.top.toInt(), it.rect.right.toInt(), it.rect.bottom.toInt())
        @Suppress("DEPRECATION") info.setBoundsInParent(r)
        info.setBoundsInScreen(Rect(r.left + loc[0], r.top + loc[1], r.right + loc[0], r.bottom + loc[1]))
        if (it.clickable) { info.isClickable = true; info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK) }
        it.checked?.let { c -> info.isCheckable = true; @Suppress("DEPRECATION") run { info.isChecked = c } }
        if (it.scrollable) {
            info.isScrollable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
        for ((aid, name) in it.customActions) info.addAction(AccessibilityNodeInfo.AccessibilityAction(aid, name))
        info.isAccessibilityFocused = focusedId == virtualViewId
        info.addAction(
            if (focusedId == virtualViewId) AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            else AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS
        )
        return info
    }

    override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualViewId == View.NO_ID) return host.performAccessibilityAction(action, arguments)
        return when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (focusedId == virtualViewId) return false
                val old = focusedId
                focusedId = virtualViewId
                if (old != View.NO_ID) send(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                send(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                host.invalidate()
                true
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                if (focusedId != virtualViewId) return false
                focusedId = View.NO_ID
                send(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                host.invalidate()
                true
            }
            else -> {
                val done = source.a11yAction(virtualViewId, action)
                if (done && action == AccessibilityNodeInfo.ACTION_CLICK) send(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED)
                if (done) send(virtualViewId, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                done
            }
        }
    }

    /** Berührung mit TalkBack (Erkunden per Berührung): Element unter dem Finger melden. true = verarbeitet. */
    fun onHover(event: MotionEvent): Boolean {
        if (am?.isEnabled != true || !am.isTouchExplorationEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val id = source.a11yItems().firstOrNull { it.rect.contains(event.x, event.y) }?.id ?: View.NO_ID
                setHovered(id)
                return id != View.NO_ID
            }
            MotionEvent.ACTION_HOVER_EXIT -> { setHovered(View.NO_ID); return true }
        }
        return false
    }

    private fun setHovered(id: Int) {
        if (id == hoveredId) return
        val old = hoveredId
        hoveredId = id
        if (id != View.NO_ID) send(id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
        if (old != View.NO_ID) send(old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
    }

    /** Ereignis für ein virtuelles Element an das System schicken (nur wenn ein Dienst wie TalkBack läuft). */
    fun send(id: Int, type: Int) {
        if (am?.isEnabled != true) return
        val it = item(id) ?: return
        val e = AccessibilityEvent(type)
        e.packageName = host.context.packageName
        e.className = it.className
        e.contentDescription = it.label + (it.state?.let { s -> ", $s" } ?: "")
        e.setSource(host, id)
        host.parent?.requestSendAccessibilityEvent(host, e)
    }

    /** Text vorlesen (Meldungen der Meldungszeile, neuer Zustand nach einer Aktion) */
    fun announce(text: String) {
        if (am?.isEnabled != true) return
        @Suppress("DEPRECATION") host.announceForAccessibility(text)
    }

    companion object {
        const val SHUTTER = 1
        const val TITLE = 2
        const val SETTINGS = 3
        const val VIEWFINDER = 4
        const val STATUS = 5
        const val ZOOM = 6
        const val HISTOGRAM = 7
        const val EV = 8
        const val AF_LOCK = 9
        const val THUMB = 10
        /** eigene Aktionen der Zoom-Reihe: auf eine Linse fahren (12, 24, 110 mm) */
        const val ACTION_LENS_BASE = 0x7f0f0100
    }
}
