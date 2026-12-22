package com.kid.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

public enum class SettingsChallengeStatus(public val rawValue: String) {
    IDLE("idle"),
    SENDING("sending"),
    PENDING("pending"),

    /** The ask could not be sent; nothing reached the grownup or the age check. */
    ERROR("error"),

    /** The sent challenge failed or expired, or it passed with asked permissions still off. */
    FAIL("fail"),
}

/** The in-flight ask to the player's grownup, and the permissions it asks for. */
public class SettingsChallengeState(
    public val status: SettingsChallengeStatus,
    public val permissions: List<PermissionName> = emptyList(),
    public val challengeId: String? = null,
    /** What the challenge asks for: a grownup's approval, or the player's own age check. Null until known. */
    public val challengeKind: KIDChallengeKind? = null,
    /** While pending, what a grownup with the player needs to approve on their own phone; null when there is none. */
    public val parentCode: ParentCode? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is SettingsChallengeState &&
            status == other.status &&
            permissions == other.permissions &&
            challengeId == other.challengeId &&
            challengeKind == other.challengeKind &&
            parentCode == other.parentCode

    override fun hashCode(): Int {
        var result = status.hashCode()
        result = 31 * result + permissions.hashCode()
        result = 31 * result + (challengeId?.hashCode() ?: 0)
        result = 31 * result + (challengeKind?.hashCode() ?: 0)
        result = 31 * result + (parentCode?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "SettingsChallengeState(status=$status, " +
            "permissions=$permissions, " +
            "challengeId=$challengeId, " +
            "challengeKind=$challengeKind, " +
            "parentCode=$parentCode)"
}

@KIDInternalApi
public data class SettingsState(
    val session: Session? = null,
    val isLoaded: Boolean = false,
    val error: KIDError? = null,
    val challenge: SettingsChallengeState,
    /** Whether the pending ask has been emailed, so a view stops offering to email it. */
    val askEmailed: Boolean = false,
    /**
     * Why the ask on screen failed to send, while it is still on screen; a view shows it instead of keeping its own copy
     * of a call's result. Null once a newer ask starts, the email goes or the ask ends.
     */
    val askError: KIDError? = null,
)

@KIDInternalApi
public data class SettingsInputs(val sessionId: String, val challengeId: String? = null)

/** Drives the settings menu: reads the session's permissions, changes them, and asks the grownup for more. */
public class SettingsController @KIDInternalApi constructor(
    private val client: KIDClient,
    scope: CoroutineScope,
    private val initial: SettingsInputs,
    private val onChallenge: ((String) -> Unit)? = null,
    private val sessions: SessionStore? = null,
    /** The app-wide watcher that keeps polling an ask after this controller is destroyed; without one, the controller
     * polls its own asks only while started. */
    asks: AskWatcher? = null,
    pollIntervalMs: Int? = null,
    now: () -> Instant = Instant::now,
    setTimer: SetTimer? = null,
    clearTimer: ClearTimer? = null,
    log: KIDLog? = null,
) {
    private val log: KIDLog = log ?: defaultLog

    @KIDInternalApi
    public val tasks: TaskTracker = TaskTracker(scope)

    private val ownsAsks = asks == null
    private val asks: AskWatcher = asks
        ?: AskWatcher(client, scope, sessions, pollIntervalMs, now, setTimer, clearTimer, log, tasks)

    private var started = false
    private var resumed = false

    // Moves only with a committed session, so a read always asks about the newest one.
    private var etag: String? = null
    private val order: SessionOrder = sessions?.order ?: SessionOrder()
    private var rereading = false
    private var rereadAgain = false
    private var sessionsSubscription: Any? = null
    private var asksSubscription: Any? = null
    private var attachment: Any? = null


    // The ask while it is being sent, or once sending failed; after that the watcher holds it. It shows only while the
    // upgrade() that set it still owns the session's ask (localGeneration; null for the resumed ask before start).
    private var local: SettingsChallengeState? =
        initial.challengeId?.let { SettingsChallengeState(SettingsChallengeStatus.PENDING, challengeId = it) }
    private var localGeneration: Int? = null
    private var localError: KIDError? = null

    private val mutableState = MutableStateFlow(SettingsState(challenge = challengeState()))

    @KIDInternalApi
    public val state: StateFlow<SettingsState> = mutableState.asStateFlow()

    private var current: SettingsState
        get() = mutableState.value
        set(value) {
            mutableState.value = value
            clearFailuresOnceEnabled()
        }

    private fun shownLocal(): SettingsChallengeState? =
        local?.takeIf { localGeneration.let { g -> g == null || asks.owns(initial.sessionId, g) } }

    private fun challengeState(): SettingsChallengeState {
        shownLocal()?.let { return it }
        val ask = asks.get(initial.sessionId) ?: return SettingsChallengeState(SettingsChallengeStatus.IDLE)
        val status = if (ask.status == PendingAsk.Status.PENDING) SettingsChallengeStatus.PENDING else SettingsChallengeStatus.FAIL
        return SettingsChallengeState(
            status,
            ask.permissions,
            ask.challengeId,
            ask.challengeKind,
            ask.parentCode.takeIf { ask.status == PendingAsk.Status.PENDING },
        )
    }

    private fun syncChallenge() {
        val shown = shownLocal()
        val ask = asks.get(initial.sessionId)?.takeIf { shown == null }
        val pending = ask?.status == PendingAsk.Status.PENDING
        val askError = if (shown != null) localError.takeIf { shown.status == SettingsChallengeStatus.ERROR } else ask?.sendError.takeIf { pending }
        current = current.copy(challenge = challengeState(), askEmailed = pending && ask?.emailed == true, askError = askError)
    }

    private fun setLocal(generation: Int, next: SettingsChallengeState?, error: KIDError? = null) {
        local = next
        localGeneration = generation
        localError = error
        syncChallenge()
    }

    /**
     * A session response commits only if no request sent after it has committed (one order per client, in the session
     * store). A dropped one may still hold a write the newer read missed, so the session is read once more. Returns
     * whether it committed.
     */
    private fun commitSession(ticket: Int, session: Session, nextEtag: String?): Boolean {
        if (!order.admit(initial.sessionId, ticket)) {
            tasks.spawn { readAgain() }
            return false
        }
        etag = nextEtag
        commitSession(session)
        return true
    }

    private suspend fun readAgain() {
        if (rereading) {
            rereadAgain = true
            return
        }
        rereading = true
        try {
            do {
                rereadAgain = false
                loadSession()
            } while (rereadAgain)
        } finally {
            rereading = false
        }
    }

    private fun commitSession(session: Session?) {
        val prev = current.session
        current = current.copy(session = session, isLoaded = true, error = null)
        session?.takeIf { it != prev }?.let { sessions?.publish(it) }
    }

    // A failure is superseded once all its permissions are on, so it doesn't return if they go off again.
    private fun clearFailuresOnceEnabled() {
        val session = current.session ?: return
        val enabled = session.permissions.filter { it.enabled }.map { it.permissionName }.toSet()
        fun allOn(names: List<PermissionName>) = names.isNotEmpty() && names.all { it in enabled }
        local?.let {
            if (it.status == SettingsChallengeStatus.ERROR && allOn(it.permissions)) {
                local = null
                localGeneration = null
                localError = null
                syncChallenge()
            }
        }
        val ask = asks.get(initial.sessionId) ?: return
        if (ask.status == PendingAsk.Status.FAIL && allOn(ask.permissions)) asks.clear(initial.sessionId)
    }

    private fun adoptSession(session: Session) {
        if (session == current.session || session.sessionId != initial.sessionId) return
        etag = null
        commitSession(session)
    }

    // A restarted controller missed what was published while it was stopped.
    private fun catchUpSession() {
        if (current.session == null) return
        sessions?.current(initial.sessionId)?.let(::adoptSession)
    }

    // Answers with the session as committed: a dropped response answers with the committed copy, never itself.
    private suspend fun loadSession(): SessionReread? {
        val ticket = order.take(initial.sessionId)
        try {
            val read = client.sessionGet(initial.sessionId, etag)
            if (read.notModified) return current.session?.let(SessionReread::Read)
            if (read.session == null) {
                current = current.copy(error = read.notFound ?: toKIDError(null))
                return SessionReread.Gone
            }
            val committed = if (commitSession(ticket, read.session, read.etag)) read.session else current.session
            return committed?.let(SessionReread::Read)
        } catch (error: Exception) {
            rethrowCancellation(error)
            log(LogLevel.ERROR, "could not load the session $error")
            current = current.copy(error = toKIDError(error))
            return null
        }
    }

    @KIDInternalApi
    public fun start() {
        if (started) return
        started = true
        if (sessionsSubscription == null) sessionsSubscription = sessions?.subscribe(::adoptSession)
        catchUpSession()
        if (asksSubscription == null) asksSubscription = asks.subscribe(::syncChallenge)
        if (attachment == null) attachment = asks.attach(initial.sessionId, ::loadSession)
        if (ownsAsks) asks.start()
        tasks.spawn { loadSession() }
        if (!resumed) {
            resumed = true
            val challengeId = initial.challengeId
            if (challengeId != null && asks.get(initial.sessionId) == null) {
                asks.watch(initial.sessionId, challengeId, emptyList(), delay = 0)
            }
            local = null
            localGeneration = null
        }
        syncChallenge()
    }

    @KIDInternalApi
    public suspend fun change(name: PermissionName, enabled: Boolean): KIDResult {
        val ticket = order.take(initial.sessionId)
        return when (val result = client.sessionChange(initial.sessionId, name, enabled)) {
            is SessionChangeResult.Failed -> KIDResult(ok = false, error = result.error)
            is SessionChangeResult.Ok -> {
                commitSession(ticket, result.session, null)
                KIDResult(ok = true)
            }
        }
    }

    @KIDInternalApi
    public suspend fun upgrade(names: List<PermissionName>, approverEmail: String? = null): KIDResult {
        val email = approverEmail?.takeIf { it.isNotEmpty() }
        val sessionId = initial.sessionId
        // This call owns the session's ask until a newer upgrade() starts. After every await, a call that no longer owns
        // it still returns its result, but changes nothing.
        val generation = asks.begin(sessionId)
        val owns = { asks.owns(sessionId, generation) }
        val shown = asks.get(sessionId)
        // An email for the ask already shown as a code goes to that same challenge, so the code stays valid: to the
        // given grownup, or with none given, to the linked one.
        val emailTo = email != null || current.session?.hasApproverEmail != false
        if (emailTo && shown != null && shown.status == PendingAsk.Status.PENDING && !shown.emailed &&
            shown.permissions.size == names.size && shown.permissions.toSet() == names.toSet()
        ) {
            asks.setSendError(sessionId, shown.challengeId, null)
            val sent = try {
                client.challengeSendEmail(shown.challengeId, email)
            } catch (error: Exception) {
                rethrowCancellation(error)
                SendEmailResult(ok = false, error = toKIDError(error))
            }
            if (!sent.ok) {
                val error = sent.error ?: toKIDError(null)
                log(LogLevel.ERROR, "could not send the challenge email $error")
                // An email typed for this ask is sent from the form that shows its own failure; the ask itself keeps
                // the failure of an email to the linked grownup, which has no form.
                if (owns() && email == null) asks.setSendError(sessionId, shown.challengeId, error)
                return KIDResult(ok = false, error = error)
            }
            // The ask may have a newer code, or have ended, by now: mark only the ask still waiting, as it stands.
            if (owns() && asks.markEmailed(sessionId, shown.challengeId)) onChallenge?.invoke(shown.challengeId)
            return KIDResult(ok = true)
        }
        asks.clear(sessionId)
        setLocal(generation, SettingsChallengeState(SettingsChallengeStatus.SENDING, names))
        var challengeKind: KIDChallengeKind? = null
        fun fail(challengeId: String?, error: KIDError): KIDResult {
            if (owns()) {
                setLocal(generation, SettingsChallengeState(SettingsChallengeStatus.ERROR, names, challengeId, challengeKind), error)
            }
            return KIDResult(ok = false, error = error)
        }
        fun watch(challengeId: String, parentCode: ParentCode?, emailed: Boolean, sendError: KIDError?) {
            if (!owns()) return
            local = null
            asks.watch(sessionId, challengeId, names, challengeKind = challengeKind, parentCode = parentCode, emailed = emailed)
            if (sendError != null) asks.setSendError(sessionId, challengeId, sendError)
        }
        try {
            val result = client.sessionUpgrade(sessionId, names)
            val challenge = result.challenge
            if (challenge == null) {
                loadSession()
                if (owns()) setLocal(generation, null)
                return KIDResult(ok = true)
            }
            challengeKind = settingsChallengeKindOf(challenge.type)
            // Nothing is sent without the player's email; the next call asks again, and this challenge just expires.
            if (challengeKind == KIDChallengeKind.AGE_ASSURANCE && email == null) {
                return fail(null, KIDError(0, KIDErrorCode.INVALID_REQUEST, "The player's email is needed to verify their age."))
            }
            val parentCode = if (challengeKind == KIDChallengeKind.PARENTAL_CONSENT) ParentCode.of(challenge) else null
            if (email == null && current.session?.hasApproverEmail == false) {
                if (parentCode == null) {
                    return fail(null, KIDError(0, KIDErrorCode.INVALID_REQUEST, "The grownup's email is needed to send the request."))
                }
                // Not reported to onChallenge: only an emailed ask is resumable.
                watch(challenge.challengeId, parentCode, emailed = false, sendError = null)
                return KIDResult(ok = true)
            }
            val sent = client.challengeSendEmail(challenge.challengeId, email)
            if (!sent.ok) {
                val error = sent.error ?: toKIDError(null)
                // With a code the ask stays up; asking again with the same permissions retries the email.
                if (parentCode == null) return fail(challenge.challengeId, error)
                watch(challenge.challengeId, parentCode, emailed = false, sendError = error)
                return KIDResult(ok = false, error = error)
            }
            // Reported only after the email is sent, so a resume never picks up an un-emailed challenge.
            if (owns()) onChallenge?.invoke(challenge.challengeId)
            watch(challenge.challengeId, parentCode, emailed = true, sendError = null)
            return KIDResult(ok = true)
        } catch (error: Exception) {
            rethrowCancellation(error)
            log(LogLevel.ERROR, "could not start the settings challenge $error")
            return fail(null, toKIDError(error))
        }
    }

    /** Replaces the pending ask's expired parent code with a new one for the same request. */
    @KIDInternalApi
    public suspend fun refreshParentCode(): KIDResult {
        val ask = asks.get(initial.sessionId)
        if (ask?.parentCode == null || ask.status != PendingAsk.Status.PENDING) {
            return KIDResult(ok = false, error = KIDError(0, KIDErrorCode.INVALID_REQUEST, "There is no code to replace."))
        }
        return asks.refreshParentCode(initial.sessionId, ask.challengeId)
    }

    @KIDInternalApi
    public suspend fun refresh() {
        loadSession()
    }

    @KIDInternalApi
    public fun destroy() {
        if (ownsAsks) asks.stop()
        attachment?.let { asks.detach(initial.sessionId, it) }
        attachment = null
        asksSubscription?.let(asks::unsubscribe)
        asksSubscription = null
        sessionsSubscription?.let { sessions?.unsubscribe(it) }
        sessionsSubscription = null
        started = false
    }
}
