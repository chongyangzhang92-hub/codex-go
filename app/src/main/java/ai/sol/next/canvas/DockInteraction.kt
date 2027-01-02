// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView

/** Selection and navigation must respect a change of worker, even on a reused display. */
internal fun DockScreen.owns(slot: SlotView) =
    matches(slot) && revision == slot.controlEpoch && manual == slot.humanTakeover

internal fun DockScreen.afterTakeover(slot: SlotView): DockScreen? {
    if (!active || manual || !matches(slot) || !slot.humanTakeover ||
        slot.status != "human_takeover" || slot.controlEpoch != revision + 1) return null
    return dockScreens(listOf(slot)).singleOrNull()
}

/** Never carry editor contents or the cursor from a chat into a different worker. */
internal class DockDrafts {
    private data class Owner(val key: String, val display: Int, val revision: Long, val voice: Any?)
    private fun DockScreen.owner(voice: Any? = null) = Owner(key, display, revision, voice)
    private var current: Owner? = null
    private data class Saved(val text: String, val version: Any)
    private val values = mutableMapOf<Owner?, Saved>()
    var version: Any = Any()
        private set

    fun edited() { version = Any() }

    /** A late receipt consumes only the exact submitted draft, including when folded. */
    fun delivered(sent: Any): Boolean {
        if (sent === version) return true
        values.entries.removeAll { it.value.version === sent }
        return false
    }

    fun switch(screen: DockScreen?, visible: List<DockScreen>, voice: DockSkydiveState? = null,
               read: () -> String): String? {
        // A live draft never becomes ordinary chat or guidance. Folding temporarily unmounts
        // the preview, but the call still owns both the text and the cursor.
        val scope = voice?.session?.draftScope.takeIf { voice?.active == true }
        val next = if (scope != null) voice?.target?.owner(scope) else screen?.owner()
        fun retained(key: Owner) = visible.any { it.owner(key.voice) == key } &&
            (scope == null || key.voice == null || key.voice === scope)
        values.keys.removeAll { key -> key != null && key != next && !retained(key) }
        if (next == current) return null
        val old = current
        if (old == null || retained(old)) {
            val text = read()
            if (text.isNotEmpty()) values[old] = Saved(text, version) else values.remove(old)
        }
        current = next
        val saved = values.remove(next)
        version = saved?.version ?: Any()
        return saved?.text.orEmpty()
    }

    fun reset() { current = null; values.clear(); edited() }
}

/** A press belongs to the controls as displayed on DOWN, not to a recycled button. */
internal fun DockState.sameControls(next: DockState): Boolean {
    fun same(a: DockScreen?, b: DockScreen?) =
        if (a == null || b == null) a == b
        else a.sameTarget(b) && a.guidance == b.guidance && a.active == b.active &&
            a.shielded == b.shielded && a.waiting == b.waiting
    return open == next.open && grid == next.grid && options == next.options && confirm == next.confirm &&
        control == next.control && freefall == next.freefall && sharing == next.sharing &&
        working == next.working && voiceActive == next.voiceActive && speaking == next.speaking &&
        liveVoice.active == next.liveVoice.active && liveVoice.muted == next.liveVoice.muted &&
        liveVoice.session === next.liveVoice.session &&
        same(monitor, next.monitor) && same(tracked, next.tracked) &&
        same(liveVoice.target, next.liveVoice.target)
}

/** Stop and end-session belong to the call, even when a fresh preview invalidates content actions. */
internal fun DockState.acceptsControlPress(next: DockState, callControl: Boolean) =
    if (callControl) open == next.open && liveVoice.sameCall(next.liveVoice) else sameControls(next)

/** A displaced drag handle owns only a move. A stale tap must still be cancelled. */
internal fun DockState?.cancelRelease(next: DockState, callControl: Boolean, dragging: Boolean) =
    (callControl || !dragging) && this?.acceptsControlPress(next, callControl) != true

/** Only an unchanged call or dictation session can update a label in place. */
internal fun DockState.onlyVoiceText(next: DockState): Boolean = when {
    liveVoice.sameCall(next.liveVoice) && next.liveVoice.error == null ->
        copy(liveVoice = liveVoice.copy(statusText = next.liveVoice.statusText)) == next
    listening && !liveVoice.active && statusKind == DockStatusKind.NONE && next.status.isNotBlank() ->
        copy(status = next.status, rawStatus = true) == next
    else -> false
}

// Compact controls show a generic phase. Takeover and consent use fixed notices.
internal val DockState.showsVoiceText get() = open && (liveVoice.active ||
    listening && rawStatus && !control && !confirm)

/** A delayed IME Send must not submit the editor that replaced the original one. */
internal data class DockEditorOwner(
    val session: DockVoiceSession?, val key: String?, val display: Int?, val revision: Long?, val manual: Boolean?,
)

internal fun DockState.editorOwner(): DockEditorOwner {
    val screen = if (liveVoice.active) liveVoice.target else monitor
    return DockEditorOwner(liveVoice.session, screen?.key, screen?.display, screen?.revision, screen?.manual)
}

internal fun DockState.guideFromEditor(): DockScreen? =
    currentMonitor()?.takeIf { it.active && it.guidance && !it.manual && !it.waiting &&
        !it.shielded && !voiceActive && !speaking }

internal val DockState.liveEditor: Boolean
    get() = open && liveVoice.active && liveVoice.session != null && liveVoice.target != null &&
        !confirm && !control && !sharing && !working

internal val DockState.canSubmitEditor: Boolean
    get() {
        if (!open) return false
        if (!liveVoice.active) return if (grid) guideFromEditor() != null else canSubmitFromKeyboard && monitor == null
        val session = liveVoice.session ?: return false
        val assigned = liveVoice.target ?: return false
        val visible = currentMonitor() ?: return false
        return liveEditor && assigned.sameTarget(visible) && !visible.manual && !visible.waiting &&
            !visible.shielded && visible.active == session.worker &&
            (!session.worker || assigned.guidance && visible.guidance)
    }

internal val DockState.showMonitor: Boolean
    get() = monitor != null && (!liveVoice.active || options || liveVoice.session?.fromMonitor == true)

/** Compare the complete set of window attributes that this controller mutates. */
internal data class DockLayout(val x: Int, val y: Int, val width: Int, val height: Int, val flags: Int)
