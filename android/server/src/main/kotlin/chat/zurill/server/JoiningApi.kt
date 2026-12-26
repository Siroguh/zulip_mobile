package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal fun JsonObject.joinPolicy(): JoinPolicy? {
    fun flag(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val invite = flag("realm_invite_required") ?: return null
    val listed = flag("realm_emails_restricted_to_domains") ?: return null
    val blocked = flag("realm_disallow_disposable_email_addresses") ?: return null
    return JoinPolicy(invite, EmailRule.entries.single { it.listed == listed && it.blockDisposable == blocked })
}

@Serializable internal class DomainResponse(private val domains: List<Row>) {
    @Serializable class Row(val domain: String, @SerialName("allow_subdomains") val subdomains: Boolean)

    fun snapshot(): List<AllowedDomain> {
        val names = mutableSetOf<String>()
        return domains.map {
            if (emailDomain(it.domain) != it.domain || !names.add(it.domain)) throw ChatFailure(Problem.Server)
            AllowedDomain(it.domain, it.subdomains)
        }
    }
}

internal suspend fun Api.changeJoining(change: JoinChange) {
    val path = "realm/domains"
    when (change) {
        is JoinChange.Invitation -> updateOrganization(mapOf("invite_required" to change.required.toString()))
        is JoinChange.Emails -> updateOrganization(buildMap {
            require(change.before != change.after)
            if (change.before.listed != change.after.listed) put("emails_restricted_to_domains", change.after.listed.toString())
            if (change.before.blockDisposable != change.after.blockDisposable)
                put("disallow_disposable_email_addresses", change.after.blockDisposable.toString())
        })
        is JoinChange.Add -> {
            val name = change.domain.name
            val result = post(path, mapOf("domain" to if (featureLevel in 1..62) JsonPrimitive(name).toString() else name,
                "allow_subdomains" to change.domain.subdomains.toString()))
            result.requireApplied()
            val created = result["new_domain"] as? JsonArray
            if (created?.size != 2 || created[1] != JsonPrimitive(name) || ((created[0] as? JsonPrimitive)?.longOrNull ?: 0) <= 0)
                throw ChatFailure(Problem.Server)
        }
        is JoinChange.Toggle -> form<JsonObject>("PATCH", "$path/${change.domain.name}",
            mapOf("allow_subdomains" to (!change.domain.subdomains).toString())).requireApplied()
        is JoinChange.Remove -> form<JsonObject>("DELETE", "$path/${change.domain.name}", emptyMap()).requireApplied()
    }
}
