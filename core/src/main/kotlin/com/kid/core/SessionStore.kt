package com.kid.core

/**
 * Orders the reads and writes of each session: a request takes a ticket when it is sent, and its response may commit
 * only if no request sent after it has committed already. Send order is the only order a client knows.
 */
@KIDInternalApi
public class SessionOrder {
    private val sent = mutableMapOf<String, Int>()
    private val committed = mutableMapOf<String, Int>()

    /** A ticket for a session request about to be sent. */
    public fun take(sessionId: String): Int = ((sent[sessionId] ?: 0) + 1).also { sent[sessionId] = it }

    /** Whether the response to [ticket] may commit; if so, it becomes the session's newest commit. */
    public fun admit(sessionId: String, ticket: Int): Boolean {
        if (ticket <= (committed[sessionId] ?: 0)) return false
        committed[sessionId] = ticket
        return true
    }
}

/**
 * The latest copy of each session, shared by every controller on one client, so a permission changed through
 * settings reaches the permission gate on the same session.
 */
@KIDInternalApi
public class SessionStore {
    private val latest = mutableMapOf<String, Session>()
    private val listeners = mutableMapOf<Any, (Session) -> Unit>()

    /** One order for every controller on the client, so a gate and each settings screen commit sessions in it. */
    public val order: SessionOrder = SessionOrder()

    public fun publish(session: Session) {
        if (latest[session.sessionId] == session) return
        latest[session.sessionId] = session
        listeners.values.toList().forEach { it(session) }
    }

    public fun current(sessionId: String): Session? = latest[sessionId]

    public fun subscribe(listener: (Session) -> Unit): Any {
        val token = Any()
        listeners[token] = listener
        return token
    }

    public fun unsubscribe(token: Any) {
        listeners.remove(token)
    }
}
