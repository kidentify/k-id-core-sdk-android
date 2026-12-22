package com.kid.core.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kid.core.KIDChallengeKind
import com.kid.core.KIDError
import com.kid.core.KIDErrorCode
import com.kid.core.KIDResult
import com.kid.core.ManagedBy
import com.kid.core.Permission
import com.kid.core.PermissionName
import com.kid.core.SettingsChallengeState
import com.kid.core.SettingsChallengeStatus
import com.kid.core.permissionSettings
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class VerifyAgeStep { VERIFY, EMAIL, SENDING }

/**
 * Where a Verify age row goes once its own request returns. A failure puts it back to its button with the error, so the
 * player starts over; without an email, INVALID_REQUEST is the age check asking for the player's email instead.
 */
internal fun verifyAgeStep(res: KIDResult, sentEmail: Boolean): Pair<VerifyAgeStep, KIDErrorCode?> {
    if (res.ok) return VerifyAgeStep.VERIFY to null
    val code = res.error?.code ?: KIDErrorCode.UNAVAILABLE
    if (!sentEmail && code == KIDErrorCode.INVALID_REQUEST) return VerifyAgeStep.EMAIL to null
    return VerifyAgeStep.VERIFY to code
}

/**
 * Whether the grownup ask button takes a press: never while an ask from it is still sending, and while a request waits,
 * only to retry its failed email.
 */
internal fun grownupAskEnabled(inFlight: Boolean, retryEmail: Boolean, asking: Boolean, emailInvalid: Boolean): Boolean =
    !asking && (!inFlight || retryEmail) && !emailInvalid

private fun SettingsChallengeState.settledFailure(kind: KIDChallengeKind): Boolean =
    status == SettingsChallengeStatus.FAIL && challengeKind == kind

internal fun ageCheckFailed(challenge: SettingsChallengeState, permission: PermissionName, failedCode: KIDErrorCode?): Boolean =
    failedCode == null && challenge.settledFailure(KIDChallengeKind.AGE_ASSURANCE) && permission in challenge.permissions

/**
 * Whether the ask on screen is a grownup ask rather than a Verify age row's own age check: by its kind, or before the kind
 * is known, by its permissions, which a grownup ask only has guardian-managed.
 */
internal fun isGrownupAsk(challenge: SettingsChallengeState, permissions: List<Permission>): Boolean {
    challenge.challengeKind?.let { return it == KIDChallengeKind.PARENTAL_CONSENT }
    return challenge.permissions.isNotEmpty() &&
        challenge.permissions.all { name -> permissions.any { it.permissionName == name && it.managedBy == ManagedBy.GUARDIAN } }
}

internal fun enabledNames(permissions: List<Permission>): Set<PermissionName> =
    permissions.filter { it.enabled }.map { it.permissionName }.toSet()

internal enum class GrownupFailure { OWN_ASK, DECLINED }

/**
 * The grownup form's failure, from controller state alone, while any permission it asked for is still off: a settled
 * ask, or one still waiting whose email failed ([askError]). A failed ask whose kind is still unknown is shown as the
 * grownup's. A result that returns late never lands here.
 */
internal fun grownupFailure(challenge: SettingsChallengeState, askError: KIDError?, permissions: List<Permission>): GrownupFailure? {
    val grownup = isGrownupAsk(challenge, permissions) ||
        (challenge.challengeKind == null && challenge.status == SettingsChallengeStatus.FAIL)
    val failed = challenge.status == SettingsChallengeStatus.ERROR || challenge.status == SettingsChallengeStatus.FAIL || askError != null
    val on = enabledNames(permissions)
    if (!grownup || !failed || challenge.permissions.all { it in on }) return null
    return if (challenge.status == SettingsChallengeStatus.FAIL) GrownupFailure.DECLINED else GrownupFailure.OWN_ASK
}

/**
 * The grownup form's staged set after a challenge change: a failed ask's permissions still off are staged again for a
 * retry (a grownup ask whose own request failed, or one the challenge settled as fail; not a resumed ask that failed
 * before its kind was known), and a staged permission that turned on is unstaged.
 */
internal fun grownupRestage(
    challenge: SettingsChallengeState,
    staged: List<PermissionName>,
    permissions: List<Permission>,
): List<PermissionName> {
    val on = enabledNames(permissions)
    val again = (challenge.status == SettingsChallengeStatus.ERROR && isGrownupAsk(challenge, permissions)) ||
        challenge.settledFailure(KIDChallengeKind.PARENTAL_CONSENT)
    return if (again && staged.isEmpty()) {
        challenge.permissions.filter { it !in on }
    } else {
        grownupUnstage(staged, on)
    }
}

internal fun grownupUnstage(staged: List<PermissionName>, enabled: Set<PermissionName>): List<PermissionName> =
    staged.filter { it !in enabled }

@Composable
private fun PlayerRow(permission: Permission) {
    val core = requireCore()
    val settings = requireSettings()
    val t = core.strings.settings
    val a = core.appearance
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val name = format(t.enabledLabel, mapOf("permission" to core.strings.permissionName(permission.name)))
    KIDElement(a, ElementName.ROW, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            KIDElement(a, ElementName.LABEL, modifier = Modifier.weight(1f)) { KIDText(name) }
            KIDElement(a, ElementName.CONTROL_COLUMN) {
                Column(horizontalAlignment = Alignment.End) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        KIDElement(a, ElementName.MUTED) { KIDText(if (permission.enabled) t.on else t.off) }
                        Switch(
                            checked = permission.enabled,
                            enabled = !busy,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    busy = true
                                    failed = !settings.change(permission.permissionName, enabled).ok
                                    busy = false
                                }
                            },
                            colors = SwitchDefaults.colors(checkedTrackColor = a.variables.colorPrimary),
                            modifier = Modifier.semantics { contentDescription = name },
                        )
                    }
                    if (failed) KIDAlert(a, t.error)
                }
            }
        }
    }
}

// The challenge comes in as a parameter, not read from the controller here: Compose skips a row whose parameters are
// unchanged, so a kind or permissions filled in later by the stream would otherwise never reach it.
@Composable
private fun VerifyAgeRow(permission: Permission, challenge: SettingsChallengeState, disabled: Boolean) {
    val core = requireCore()
    val settings = requireSettings()
    val s = settings.permissionSettings
    val strings = core.strings
    val t = strings.settings
    val a = core.appearance
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(VerifyAgeStep.VERIFY) }
    var failedCode by remember { mutableStateOf<KIDErrorCode?>(null) }
    var email by remember { mutableStateOf("") }
    val name = format(t.enabledLabel, mapOf("permission" to strings.permissionName(permission.name)))
    val mine = challenge.challengeKind == KIDChallengeKind.AGE_ASSURANCE && permission.permissionName in challenge.permissions

    suspend fun request(playerEmail: String?): KIDResult {
        step = VerifyAgeStep.SENDING
        failedCode = null
        val res = s.upgrade(listOf(permission.permissionName), playerEmail)
        val (next, failed) = verifyAgeStep(res, playerEmail != null)
        step = next
        failedCode = failed
        return res
    }

    if (step == VerifyAgeStep.SENDING || (mine && challenge.status == SettingsChallengeStatus.PENDING)) {
        KIDElement(a, ElementName.ROW, modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                KIDElement(a, ElementName.LABEL, modifier = Modifier.weight(1f)) { KIDText(name) }
                KIDElement(a, ElementName.MUTED) {
                    KIDText(if (step == VerifyAgeStep.SENDING) strings.verifyAge.submitting else t.verifying)
                }
            }
        }
        return
    }
    if (step == VerifyAgeStep.EMAIL) {
        // In the row's scope, not the form's: SENDING takes the form off screen, and leaving composition cancels its scope
        // mid-request, which would strand the ask after its email was already sent.
        ChallengeEmailForm(
            KIDStrings::verifyAge,
            ElementName.VERIFY_AGE,
            { email = it },
            { withContext(scope.coroutineContext) { request(email) } },
            null,
        )
        return
    }
    KIDElement(a, ElementName.ROW, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            KIDElement(a, ElementName.LABEL, modifier = Modifier.weight(1f)) { KIDText(name) }
            KIDElement(a, ElementName.CONTROL_COLUMN) {
                Column(horizontalAlignment = Alignment.End) {
                    val label = strings.verifyAge.title
                    KIDElement(
                        a,
                        ElementName.PILL,
                        ElementName.PILL_ASK,
                        modifier = Modifier
                            .clickable(enabled = !disabled, role = Role.Button, onClick = { scope.launch { request(null) } })
                            .semantics { contentDescription = "$label $name" },
                    ) { KIDText(label) }
                    failedCode?.let {
                        val message = if (it == KIDErrorCode.INVALID_REQUEST) strings.verifyAge.invalidEmail else strings.verifyAge.error
                        KIDAlert(a, message)
                    }
                    if (ageCheckFailed(challenge, permission.permissionName, failedCode)) {
                        KIDAlert(a, t.ageCheckFailed)
                    }
                }
            }
        }
    }
}

@Composable
private fun GuardianRow(permission: Permission, added: Boolean, disabled: Boolean, onToggle: () -> Unit) {
    val core = requireCore()
    val t = core.strings.settings
    val a = core.appearance
    val name = format(t.enabledLabel, mapOf("permission" to core.strings.permissionName(permission.name)))
    KIDElement(a, ElementName.ROW, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            KIDElement(a, ElementName.LABEL, modifier = Modifier.weight(1f)) { KIDText(name) }
            if (permission.enabled) {
                KIDElement(a, ElementName.MUTED) { KIDText(t.granted) }
            } else {
                val label = if (added) t.added else t.ask
                KIDElement(
                    a,
                    ElementName.PILL,
                    if (added) ElementName.PILL_ADDED else ElementName.PILL_ASK,
                    modifier = Modifier
                        .clickable(enabled = !disabled, role = Role.Button, onClick = onToggle)
                        .semantics { contentDescription = "$label $name" },
                ) { KIDText(label) }
            }
        }
    }
}

/** The permission menu without its surrounding card, for your own settings screen. */
@Composable
public fun KIDPermissionSettings(modifier: Modifier = Modifier) {
    val core = requireCore()
    val settings = requireSettings()
    val settingsState = settings.state.collectAsState().value
    val askEmailed = settingsState.askEmailed
    val s = settings.permissionSettings
    val strings = core.strings
    val t = strings.settings
    val a = core.appearance
    val scope = rememberCoroutineScope()
    var staged by remember { mutableStateOf(listOf<PermissionName>()) }
    var approverEmail by remember { mutableStateOf("") }
    var codeEmail by remember { mutableStateOf("") }
    // The ask this form is sending, so its button shows it and takes no second press.
    var asking by remember { mutableStateOf(false) }
    val inFlight = s.challenge.status == SettingsChallengeStatus.SENDING || s.challenge.status == SettingsChallengeStatus.PENDING
    val needsEmail = !s.hasApproverEmail && !inFlight
    val waiting = s.challenge.status == SettingsChallengeStatus.PENDING && s.challenge.challengeKind != KIDChallengeKind.AGE_ASSURANCE
    // The ask's failure, like the rest of it, is the controller's (askError): a result that returns late never lands here.
    val askError = settingsState.askError
    val failure = grownupFailure(s.challenge, askError, s.permissions)
    // A request whose email to the linked grownup failed keeps its code; the button retries that email.
    val retryEmail = waiting && s.challenge.parentCode != null && s.hasApproverEmail && !askEmailed
    val on = enabledNames(s.permissions)

    LaunchedEffect(s.challenge) { staged = grownupRestage(s.challenge, staged, s.permissions) }
    LaunchedEffect(on, staged) { staged = grownupUnstage(staged, on) }

    if (s.error != null && !s.isLoaded) {
        KIDAlert(a, t.error, modifier)
        return
    }
    if (!s.isLoaded) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (p in s.permissions.filter { it.managedBy != ManagedBy.PROHIBITED }) {
            val name = p.permissionName
            if (p.managedBy == ManagedBy.GUARDIAN) {
                GuardianRow(
                    permission = p,
                    added = if (inFlight) name in s.challenge.permissions else name in staged,
                    disabled = inFlight,
                    onToggle = { staged = if (name in staged) staged - name else staged + name },
                )
            } else if (p.verifiedAgeThreshold != null && !p.enabled) {
                VerifyAgeRow(p, s.challenge, disabled = inFlight || staged.isNotEmpty())
            } else {
                PlayerRow(p)
            }
        }
        if (staged.isNotEmpty() || asking || waiting) {
            KIDElement(a, ElementName.ASK_FORM, modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (needsEmail) {
                        KIDElement(a, ElementName.LABEL) { KIDText(strings.askAnAdult.title) }
                        KIDElement(a, ElementName.MUTED) { KIDText(strings.askAnAdult.description) }
                        KIDEmailField(approverEmail, { approverEmail = it }, strings.askAnAdult.emailPlaceholder)
                    }
                    val label = when {
                        asking -> t.asking
                        waiting && !retryEmail -> t.waiting
                        else -> t.askGrownup
                    }
                    val enabled = grownupAskEnabled(
                        inFlight, retryEmail, asking,
                        emailInvalid = needsEmail && approverEmail.isNotEmpty() && !isValidEmail(approverEmail),
                    )
                    KIDButton(label, enabled = enabled, onClick = {
                        val names = if (retryEmail) s.challenge.permissions else staged
                        if (names.isEmpty() || asking) return@KIDButton
                        staged = emptyList()
                        // Set before launching, so a second press before the coroutine runs never sends a second email.
                        asking = true
                        scope.launch {
                            s.upgrade(names, if (s.hasApproverEmail || approverEmail.isEmpty()) null else approverEmail)
                            asking = false
                        }
                    })
                }
            }
        }
        val parentCode = s.challenge.parentCode
        if (waiting && parentCode != null) {
            // Keyed by request, so a card's or form's own result never lands on a newer request's view.
            key(s.challenge.challengeId) {
                ParentCodeCard(parentCode, settings::refreshParentCode)
                // Once the ask is emailed, from here or anywhere else, the form gives way to the waiting button alone.
                if (!s.hasApproverEmail && !askEmailed) {
                    OrDivider()
                    ChallengeEmailForm(
                        KIDStrings::askAnAdult,
                        ElementName.ASK_AN_ADULT,
                        { codeEmail = it },
                        { s.upgrade(s.challenge.permissions, codeEmail) },
                        null,
                    )
                }
            }
        }
        if (failure == GrownupFailure.DECLINED) {
            KIDAlert(a, t.grownupDeclined)
        } else if (failure == GrownupFailure.OWN_ASK) {
            val message = when {
                s.hasApproverEmail -> t.error
                askError?.code == KIDErrorCode.INVALID_REQUEST -> strings.askAnAdult.invalidEmail
                else -> strings.askAnAdult.error
            }
            KIDAlert(a, message)
        }
    }
}

/** The all-in-one permission menu: player-managed permissions toggle, guardian-managed ones are asked for together. */
@Composable
public fun KIDSettings(modifier: Modifier = Modifier) {
    val core = requireCore()
    val a = core.appearance
    KIDElement(a, ElementName.CARD, ElementName.SETTINGS, modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            KIDElement(a, ElementName.TITLE) { KIDText(core.strings.settings.title) }
            KIDPermissionSettings()
        }
    }
}
