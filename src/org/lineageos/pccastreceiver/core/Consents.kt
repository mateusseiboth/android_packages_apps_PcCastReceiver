// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.core

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.lineageos.pccastreceiver.CastReceiver

/**
 * The questions "X wants to show something here": a notification with Decline and Accept. Each is
 * answered once: by a button, by [withdraw] when the other side gave up, or declined after a minute or
 * when receiving stops. [ask]'s callback may run on any thread.
 */
object Consents {
    const val TIMEOUT_MS = 60_000L

    private val ids = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, Question>()

    private class Question(private val onAnswer: (Boolean) -> Unit) {
        private val isAnswered = AtomicBoolean(false)

        fun answer(isAccepted: Boolean) {
            if (isAnswered.compareAndSet(false, true)) onAnswer(isAccepted)
        }
    }

    /** Shows the question and returns its id. */
    fun ask(context: Context, title: String, text: String, onAnswer: (Boolean) -> Unit): Int {
        val id = ids.getAndIncrement()
        pending[id] =
            Question { isAccepted ->
                pending.remove(id)
                Notifier.cancelConsent(context, id)
                onAnswer(isAccepted)
            }
        Notifier.showConsent(context, id, title, text)
        CastReceiver.scope.launch {
            delay(TIMEOUT_MS)
            answer(id, false)
        }
        return id
    }

    fun answer(id: Int, isAccepted: Boolean) {
        pending[id]?.answer(isAccepted)
    }

    /** The other side stopped asking: the question goes away as declined. */
    fun withdraw(id: Int) = answer(id, false)

    fun declineAll() {
        pending.keys.toList().forEach { answer(it, false) }
    }
}
