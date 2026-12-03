package com.dafeiyu.photodirector.capture

/** One AE/AF attempt at a time. Access only on the camera handler. */
internal class PrecaptureGate(private val removeTimeout: (Runnable) -> Unit) {
    private var captureId: String? = null
    private var timeout: Runnable? = null
    val busy: Boolean get() = captureId != null

    fun begin(id: String, deadline: Runnable) {
        check(!busy)
        captureId = id
        timeout = deadline
    }

    fun complete(id: String): Boolean {
        if (captureId != id) return false
        cancel()
        return true
    }

    fun cancel(): String? {
        val id = captureId
        captureId = null
        timeout?.let(removeTimeout)
        timeout = null
        return id
    }
}
