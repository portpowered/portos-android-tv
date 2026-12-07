package com.portoperatingsystem.tv.viewer

import android.util.Log
import com.portoperatingsystem.tv.cloud.MessageSender
import com.portoperatingsystem.tv.cloud.PortOsException
import java.util.concurrent.Executor

/**
 * Posts a view's messages through [MessageSender] on [executor], which must run one task at a time so the answer
 * always reaches Port OS before the `viewing-ended` of the same view.
 */
internal class SenderOutbox(private val sender: MessageSender, private val executor: Executor) : ViewerOutbox {
    override fun answer(commandId: String, viewId: String, sdp: String, done: (delivered: Boolean) -> Unit) {
        executor.execute {
            done(delivered("viewing-answer-generated") { sender.viewingAnswerGenerated(commandId, viewId, sdp) })
        }
    }

    override fun offer(commandId: String, viewId: String, sdp: String, done: (delivered: Boolean) -> Unit) {
        executor.execute {
            done(delivered("viewing-offer-generated") { sender.viewingOfferGenerated(commandId, viewId, sdp) })
        }
    }

    override fun accepted(commandId: String, viewId: String) {
        executor.execute { delivered("viewing-answer-accepted") { sender.viewingAnswerAccepted(commandId, viewId) } }
    }

    override fun failed(commandId: String, viewId: String, code: ViewFailure, message: String) {
        executor.execute {
            delivered("view-session-failed") { sender.viewSessionFailed(commandId, viewId, code, message) }
        }
    }

    override fun ended(viewId: String, reason: ViewEnd) {
        executor.execute { delivered("viewing-ended") { sender.viewingEnded(viewId, reason) } }
    }

    private fun delivered(what: String, post: () -> Unit): Boolean = try {
        post()
        true
    } catch (error: PortOsException) {
        Log.w(TAG, "$what was not delivered: ${error.message}")
        false
    }

    private companion object {
        const val TAG = "PortOsViewer"
    }
}
