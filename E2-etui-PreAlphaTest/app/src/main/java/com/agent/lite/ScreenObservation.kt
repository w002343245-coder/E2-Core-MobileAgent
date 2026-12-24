// GPT-6.3 ASTRA [GROUNDING] BEGIN
// Purpose: ScreenObservation
package com.agent.lite

import com.e2core.contracts.model.Status
import com.e2core.grounding.api.UiGroundingEngine
import com.e2core.grounding.model.*

class ScreenObservation(val strict: Boolean, val verify: Boolean) {
    private val engine = UiGroundingEngine.create()
    var observed: UiSnapshot? = null
        private set
    // A fresh read within the same tool-call batch has not yet been seen by the model.
    private var batchStarted = false
    private var batchScreen: UiSnapshot? = null
    fun startBatch() {
        batchStarted = true
        batchScreen = observed
    }
    var status: Match? = null
        private set
    var clipboardConfirmed = false
    // GPT [E2-RUNTIME-SIMPLIFY] P0-17 BEGIN
    // Purpose: 接口接受、回读和实际提交独立记录。
    var editorOpened = false
    var textExecuted = false
    var inputConfirmed = false
    val textConfirmed get() = inputConfirmed
    var submitRequested = false
    var submitExecuted = false
    var submitConfirmed = false
    var toolStatus: Status? = null
    fun confirmText(expected:String, actual:String?) {
        val expTrim = expected.trim()
        val actTrim = actual?.trim()
        inputConfirmed = textExecuted && actTrim != null && (
            actual == expected ||
                (expTrim.isNotEmpty() && (actTrim == expTrim || (expTrim.length >= 2 && actTrim.endsWith(expTrim))))
            )
    }
    val inputStatus get() = when {
        submitRequested && textConfirmed && !submitExecuted -> Status.FAILED
        !textConfirmed || submitRequested && !submitConfirmed -> Status.UNKNOWN
        else -> Status.VERIFIED
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-17 END
    var eventId: Long? = null
    var latest: UiSnapshot? = null
        private set
    var changed = false

    fun begin() {
        status = null
        clipboardConfirmed = false
        editorOpened = false
        textExecuted = false
        inputConfirmed = false
        submitRequested = false
        submitExecuted = false
        submitConfirmed = false
        toolStatus = null
        eventId = null
        changed = false
        latest = null
    }
    private fun snapshot(result: ScreenSnapshotResult): UiSnapshot {
        val nodes = result.nodes.mapNotNull { n ->
            val r = n.source ?: return@mapNotNull null
            val effectiveText = when {
                r.text.isNotBlank() -> r.text
                r.hintText.isNotBlank() -> "提示:${r.hintText}"
                else -> ""
            }
            UiNode(n.id,r.viewIdName,effectiveText,r.contentDesc,r.className,
                with(r.bounds) { Bounds(left,top,right,bottom) },r.parentSignature,
                r.siblingSignature,n.clickable,n.editable,r.enabled,r.visible,r.checked,r.selected)
        }
        val now = System.currentTimeMillis()
        val id = java.util.UUID.randomUUID().toString()
        fun build(hash: String) = UiSnapshot(id,result.packageName,result.windowId,now,
            result.screenWidth,result.screenHeight,nodes,hash)
        return build(engine.fingerprint(build("")))
    }
    fun observe(screen: ScreenSnapshotResult) {
        if (screen.blockedBySafetyFuse || screen.nodes.isEmpty()) batchScreen = null
        focus = focused(screen)
        observed = if (screen.blockedBySafetyFuse || screen.nodes.isEmpty()) null else snapshot(screen)
    }
    fun resolve(id: Int, current: ScreenSnapshotResult): IndexedUiNode? {
        status = Match.MISSING
        val old = (if (batchStarted) batchScreen else observed) ?: return null
        val target = old.nodes.singleOrNull { it.nodeId == id } ?: return null
        val result = engine.match(UiTarget(old,target),snapshot(current))
        status = result.status
        if (result.requiresReobservation) return null
        return current.nodes.singleOrNull { it.id == result.bestCandidate?.nodeId }
    }
    private var focus = emptyList<Int>()
    private fun focused(screen:ScreenSnapshotResult) = screen.nodes.filter { it.source?.focused == true }.map { it.id }
    fun compare(current: ScreenSnapshotResult) {
        if (!current.blockedBySafetyFuse && current.nodes.isNotEmpty()) {
            val after = snapshot(current)
            latest = after
            changed = observed?.let { engine.compareScreens(it,after).changed || it.nodes != after.nodes || focus != focused(current) } ?: false
        }
    }
}
// GPT-6.3 ASTRA [GROUNDING] END
