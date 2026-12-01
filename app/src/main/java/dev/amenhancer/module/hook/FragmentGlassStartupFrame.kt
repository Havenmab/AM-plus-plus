package dev.amenhancer.module.hook

import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi

/** Allows the host to submit a frame before creating the first glass session in the process. */
@RequiresApi(29)
internal class FragmentGlassStartupFrame(
    private val root: View,
    private val onCommitted: () -> Unit,
) : ViewTreeObserver.OnPreDrawListener, AutoCloseable {
    private val tree = root.viewTreeObserver
    private var closed = false
    private val finish = Runnable {
        if (closed || !root.isAttachedToWindow) return@Runnable
        if (!isVisible()) {
            tree.addOnPreDrawListener(this)
            return@Runnable
        }
        close()
        onCommitted()
    }
    // ViewRootImpl delivers this callback before other main-thread work queued for the frame.
    private val committed = Runnable { if (!closed) root.post(finish) }

    init {
        tree.addOnPreDrawListener(this)
        root.invalidate()
    }

    override fun onPreDraw(): Boolean {
        if (!closed && isVisible()) {
            tree.removeOnPreDrawListener(this)
            if (root.isHardwareAccelerated) {
                tree.registerFrameCommitCallback(committed)
            } else {
                // Software traversal has no frame commit notification.
                root.post(finish)
            }
        }
        return true
    }

    private fun isVisible() = root.isShown && root.windowVisibility == View.VISIBLE && root.width > 0 && root.height > 0

    override fun close() {
        if (closed) return
        closed = true
        if (tree.isAlive) {
            tree.removeOnPreDrawListener(this)
            tree.unregisterFrameCommitCallback(committed)
        }
        root.removeCallbacks(finish)
    }
}
