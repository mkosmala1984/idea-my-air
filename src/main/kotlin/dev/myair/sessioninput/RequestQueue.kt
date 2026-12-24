package dev.myair.sessioninput

import dev.myair.sessionview.PermissionRequest

/** The requests claude waits for, answered one at a time in the order they came. */
class RequestQueue {
    private val open = ArrayList<PermissionRequest>()

    val current: PermissionRequest? get() = open.firstOrNull()
    val size: Int get() = open.size

    fun add(request: PermissionRequest) {
        check(open.none { it.id == request.id }) { "request ${request.id} came twice" }
        open += request
    }

    /** Takes out a request that was answered or withdrawn. One answered here is withdrawn from claude's side too, so it may be gone. */
    fun remove(id: String) {
        open.removeAll { it.id == id }
    }

    fun clear() = open.clear()
}
