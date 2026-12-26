package chat.zurill.core

import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class TemporaryOrganization(
    val workspace: WorkspaceId, val signIn: UUID, val name: String, val level: Int, val plan: Int,
    val deadline: Long, val created: Long?, val uuid: UUID?,
) {
    fun destination(label: String): String? {
        if (!subdomain.matches(label) || label.startsWith("xn--")) return null
        return "https://$label.zulipchat.com".takeUnless { it == workspace.origin }
    }

    companion object {
        private val subdomain = Regex("[a-z0-9][a-z0-9-]{1,38}[a-z0-9]")
        fun cloudOrigin(origin: String) = origin.startsWith("https://") && origin.endsWith(".zulipchat.com") &&
            subdomain.matches(origin.removePrefix("https://").removeSuffix(".zulipchat.com"))
    }
}

/** Local monotonic bound from the start of the request and Zulip's server_timestamp. */
data class CloudExpiry(val organization: TemporaryOrganization, val expiresAtMillis: Long) : Change
data object CloudExpiryChanged : Change

/** Only the authenticated HTTPS client implements this capability. */
interface CloudConversionClient {
    suspend fun cloudExpiry(): CloudExpiry?
    /** Null for non-owners, empty for an owner who still needs to configure email. */
    suspend fun cloudOwner(org: TemporaryOrganization): String?
    suspend fun subdomainAvailable(org: TemporaryOrganization, label: String): Boolean
    suspend fun makePermanent(org: TemporaryOrganization, label: String)
}

data class CloudWarning(val expiry: CloudExpiry, val expired: Boolean, val owner: Boolean = false,
                        val needsEmail: Boolean = false, val failed: Boolean = false)

enum class ConversionStage { Edit, Checking, Review, Verifying, Sending, Changed, Unconfirmed, Done }

data class ConversionPanel(val organization: TemporaryOrganization, val label: String = "",
    val stage: ConversionStage = ConversionStage.Edit, val unavailable: Boolean = false, val problem: Problem? = null) {
    val destination get() = organization.destination(label)
    val locked get() = stage in setOf(ConversionStage.Sending, ConversionStage.Done, ConversionStage.Unconfirmed)
}

class CloudConversion internal constructor(private val api: CloudConversionClient, private val workspace: WorkspaceId,
    private val scope: CoroutineScope, private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val notice = MutableStateFlow<CloudWarning?>(null)
    val warning = notice.asStateFlow()
    private val mutable = MutableStateFlow<ConversionPanel?>(null)
    val panel = mutable.asStateFlow()
    private var owner: String? = null
    private var timer: Job? = null
    private var request: Job? = null

    fun disconnect() {
        timer?.cancel()
        notice.value = null
        owner = null
        // The URL change itself breaks the old foreground queue. Keep the one-shot result.
        if (mutable.value?.locked == true) return
        request?.cancel()
        mutable.value = null
    }

    internal fun apply(changes: Set<Change>) {
        when {
            Change.Disconnected in changes || Change.AccessDenied in changes -> disconnect()
            Change.Registered in changes -> {
                disconnect()
                changes.filterIsInstance<CloudExpiry>().singleOrNull()?.let(::show)
            }
            notice.value != null && (Change.AccountChanged in changes || Change.OrganizationProfileChanged in changes ||
                CloudExpiryChanged in changes) -> refresh()
        }
    }

    private fun show(expiry: CloudExpiry) {
        val org = expiry.organization
        if (org.workspace != workspace || mutable.value?.locked == true) return
        val remaining = expiry.expiresAtMillis - elapsed()
        val warning = CloudWarning(expiry, expired = remaining <= 0)
        notice.value = warning
        if (warning.expired) return
        timer = scope.launch {
            delay(remaining)
            if (mutable.value?.locked != true) {
                request?.cancel()
                mutable.value = null
                owner = null
                notice.value = warning.copy(expired = true)
            }
        }
        if (org.level < 104) return
        request = scope.launch {
            try {
                val email = api.cloudOwner(org)
                ensureActive()
                owner = email?.takeIf(::validNewEmail)
                notice.value = warning.copy(owner = owner != null, needsEmail = email == "")
            } catch (_: ChatFailure) {
                ensureActive()
                notice.value = warning.copy(failed = true)
            }
        }
    }

    fun refresh() {
        val before = notice.value ?: return
        if (mutable.value?.locked == true) return
        disconnect()
        notice.value = CloudWarning(before.expiry, before.expired)
        request = scope.launch {
            try {
                val fresh = api.cloudExpiry()
                ensureActive()
                notice.value = null
                fresh?.let(::show)
            } catch (_: ChatFailure) {
                ensureActive()
                notice.value = CloudWarning(before.expiry, elapsed() >= before.expiry.expiresAtMillis, failed = true)
            }
        }
    }

    fun open(warning: CloudWarning) {
        if (notice.value !== warning || !warning.owner || elapsed() >= warning.expiry.expiresAtMillis || mutable.value != null) return
        mutable.value = ConversionPanel(warning.expiry.organization)
    }

    fun edit(label: String) {
        val panel = mutable.value ?: return
        if (panel.stage == ConversionStage.Edit && label.length <= 40) mutable.value = ConversionPanel(panel.organization, label)
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.stage == ConversionStage.Sending || panel.stage == ConversionStage.Done) return
        request?.cancel()
        mutable.value = when (panel.stage) {
            ConversionStage.Checking, ConversionStage.Review, ConversionStage.Verifying -> panel.copy(stage = ConversionStage.Edit)
            else -> null
        }
        if (panel.stage == ConversionStage.Changed || panel.stage == ConversionStage.Unconfirmed) refresh()
    }

    fun review(panel: ConversionPanel) = check(panel, submit = false)
    fun convert(panel: ConversionPanel) = check(panel, submit = true)

    private fun check(panel: ConversionPanel, submit: Boolean) {
        val warning = notice.value ?: return
        val email = owner ?: return
        val org = panel.organization
        if (panel !== mutable.value || panel.destination == null || org != warning.expiry.organization ||
            panel.stage != (if (submit) ConversionStage.Review else ConversionStage.Edit) || elapsed() >= warning.expiry.expiresAtMillis) return
        mutable.value = panel.copy(stage = if (submit) ConversionStage.Verifying else ConversionStage.Checking, problem = null)
        request = scope.launch {
            try {
                val available = api.subdomainAvailable(org, panel.label)
                ensureActive()
                if (!available) {
                    mutable.value = panel.copy(stage = ConversionStage.Edit, unavailable = true)
                    return@launch
                }
                if (!submit) {
                    mutable.value = panel.copy(stage = ConversionStage.Review, problem = null)
                    return@launch
                }
                val fresh = api.cloudExpiry()
                ensureActive()
                if (fresh == null || fresh.organization != org || api.cloudOwner(org) != email ||
                    elapsed() >= minOf(fresh.expiresAtMillis, warning.expiry.expiresAtMillis)) {
                    ensureActive()
                    mutable.value = panel.copy(stage = ConversionStage.Changed)
                    return@launch
                }
                ensureActive()
            } catch (failure: ChatFailure) {
                ensureActive()
                mutable.value = panel.copy(stage = ConversionStage.Edit, problem = failure.problem)
                return@launch
            }
            mutable.value = panel.copy(stage = ConversionStage.Sending)
            timer?.cancel()
            notice.value = warning.copy(owner = false)
            owner = null
            mutable.value = try {
                api.makePermanent(org, panel.label)
                notice.value = null
                panel.copy(stage = ConversionStage.Done)
            } catch (_: ChatFailure) {
                panel.copy(stage = ConversionStage.Unconfirmed)
            }
        }
    }
}
