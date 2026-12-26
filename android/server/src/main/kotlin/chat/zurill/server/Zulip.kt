package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class Account(val origin: String, val email: String, val key: String) {
    // Opaque identity for reviews that must not survive credential replacement.
    internal val signIn by lazy { java.util.UUID.randomUUID() }
    companion object {
        internal fun origin(address: String): String {
            val input = address.trim()
            val url = (if ("://" in input) input else "https://$input").toHttpUrlOrNull()
            if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.encodedPath != "/" || url.query != null || url.fragment != null || '@' in input || '\\' in input
            ) throw ChatFailure(Problem.Address)
            return url.toString().removeSuffix("/")
        }

        fun create(address: String, email: String, key: String): Account {
            val origin = origin(address)
            if ('@' !in email || ':' in email || key.isBlank()) throw ChatFailure(Problem.Credentials)
            return Account(origin, email.trim(), key.trim())
        }
    }
}

class Zulip(http: OkHttpClient = OkHttpClient()) {
    private val transport = http.newBuilder().followRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(25, TimeUnit.SECONDS).build()

    suspend fun discover(address: String): LoginServer {
        val origin = Account.origin(address)
        return Api(transport, origin, null).loginServer(origin, allowSpectator = AccountPage.join(address)?.origin == origin)
    }

    suspend fun password(server: LoginServer, username: String, password: String): Account {
        val origin = Account.origin(server.origin)
        if (!server.password || username.isBlank() || password.isEmpty() || (server.requiresEmail && '@' !in username)) {
            throw ChatFailure(Problem.Credentials)
        }
        return Api(transport, origin, null).fetchKey(origin, username.trim(), password)
    }

    suspend fun jwt(server: LoginServer, token: String): LoginAccount {
        if (!server.acceptsJwt(token)) throw ChatFailure(Problem.Credentials)
        return Api(transport, Account.origin(server.origin), null).exchangeJwt(token)
    }

    suspend fun loginIcon(server: LoginServer): ByteArray? {
        val path = server.iconPath ?: return null
        val api = Api(transport, Account.origin(server.origin), null)
        val request = Request.Builder().url(api.origin + path).header("Accept-Encoding", "identity").build()
        return api.publicHttp.publicBytes(request, 512 * 1024) { response ->
            val type = response.body.contentType()
            response.code == 200 && type?.type == "image" && type.subtype == "png"
        }
    }

    suspend fun connect(account: Account): ChatClient {
        val safe = Account.create(account.origin, account.email, account.key)
        return connect(safe, safe.origin)
    }

    suspend fun unreadTotal(account: Account, userId: Long): UnreadTotal {
        val safe = Account.create(account.origin, account.email, account.key)
        return Api(transport, safe.origin, safe).unreadTotal(userId)
    }

    suspend fun alertActions(account: Account, userId: Long): AlertActionStore {
        val safe = Account.create(account.origin, account.email, account.key)
        return Api(transport, safe.origin, safe).alertActions(userId)
    }

    suspend fun pushRegistration(account: Account, userId: Long, removing: Boolean = false): PushRegistration {
        val safe = Account.create(account.origin, account.email, account.key)
        return Api(transport, safe.origin, safe).pushRegistration(userId, removing)
    }

    suspend fun backgroundAlerts(account: Account, userId: Long, before: AlertCursor?, scope: AlertScope = AlertScope(),
                                 resumedAt: Long? = null, details: AlertDetails = AlertDetails()): AlertCursor {
        val safe = Account.create(account.origin, account.email, account.key)
        return Api(transport, safe.origin, safe).backgroundAlerts(userId, before, scope, resumedAt, details)
    }

    /** Each collection opens a separate queue and signals when to recheck [backgroundAlerts].
     * On recovery, supply [onRecovered] to request a nonblocking first poll. It runs in
     * the collector's context once that poll succeeds, even when there are no events.
     * Recollect after backing off on [ChatFailure] or [ExpiredQueue]. */
    fun alertEvents(account: Account, onRecovered: (() -> Unit)? = null): Flow<Unit> = flow {
        val safe = Account.create(account.origin, account.email, account.key)
        Api(transport, safe.origin, safe).listenForAlerts(onRecovered) { emit(Unit) }
    }

    internal suspend fun connect(account: Account, origin: String): ChatClient {
        val api = Api(transport, origin, account)
        val me = api.get<User>("users/me")
        return ZulipClient(api, me.person(), account.origin.removePrefix("https://"), me.bot && me.active, me.accountKind)
    }
}

internal class Api(val http: OkHttpClient, val origin: String, account: Account?) {
    val base = "$origin/api/v1/"
    val publicHttp by lazy { http.newBuilder().cache(null).cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE).followRedirects(false).build() }
    var featureLevel: Int = 0
    var reminderNoteLimit: Int? = null
    var messageLimit: Int = LEGACY_MESSAGE_LIMIT
    var uploadLimitMiB: Int? = null
    val pendingThumbnailFormat = MutableStateFlow<String?>(null)
    val animatedThumbnailFormat = MutableStateFlow<String?>(null)
    val echoQueue = MutableStateFlow<String?>(null)
    @Volatile var account = account
        private set
    private val auth get() = account?.let { Credentials.basic(it.email, it.key, Charsets.UTF_8) }

    fun replaceKey(before: Account, key: PersonalKey) {
        if (account !== before) throw ChatFailure(Problem.Credentials)
        account = Account(before.origin, before.email, key.value)
    }

    fun thumbnailCall(image: Thumbnail, client: OkHttpClient): Call {
        val url = requireNotNull(base.toHttpUrlOrNull()).newBuilder().encodedPath(image.path).build()
        return client.newCall(Request.Builder().url(url).header("Authorization", requireNotNull(auth)).build())
    }

    suspend inline fun <reified T> get(path: String, params: Map<String, String> = emptyMap(), client: OkHttpClient = http): T {
        val url = requireNotNull((base + path).toHttpUrlOrNull()).newBuilder()
        params.forEach { (key, value) -> url.addQueryParameter(key, value) }
        return execute(Request.Builder().url(url.build()), client)
    }

    suspend fun post(path: String, params: Map<String, String>): JsonObject = form("POST", path, params)

    suspend inline fun <reified T> form(method: String, path: String, params: Map<String, String>, query: Map<String, String> = emptyMap(),
                                       requestId: java.util.UUID? = null): T {
        val url = requireNotNull((base + path).toHttpUrlOrNull()).newBuilder()
        query.forEach { (key, value) -> url.addQueryParameter(key, value) }
        val form = FormBody.Builder()
        params.forEach { (key, value) -> form.add(key, value) }
        val request = Request.Builder().url(url.build()).method(method, OneShotBody(form.build()))
        if (requestId != null) request.header("Idempotency-Key", requestId.toString())
        return execute(request)
    }

    suspend fun exchange(builder: Request.Builder, client: OkHttpClient): ApiResponse {
        auth?.let { builder.header("Authorization", it) }
        val request = builder.header("User-Agent", "Zurill-Android/0.1").build()
        return client.newCall(request).awaitReply()
    }

    suspend inline fun <reified T> execute(builder: Request.Builder, client: OkHttpClient = http): T = withContext(Dispatchers.IO) {
        val text = exchange(builder, client).text
        try {
            json.decodeFromString<T>(text)
        } catch (_: IllegalArgumentException) {
            throw ChatFailure(Problem.Server)
        }
    }
}

// Even with connection retries off, OkHttp can replay a 503 with Retry-After: 0.
internal class OneShotBody(private val form: RequestBody) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = form.contentType()
    override fun contentLength() = form.contentLength()
    override fun writeTo(sink: BufferedSink) = form.writeTo(sink)
}

internal class ApiResponse(val code: Int, val headers: Headers, val text: String)

private fun Response.retryInMillis(): Long? {
    // Zulip reports fractional seconds in the JSON body. Never round a wait down.
    val seconds = runCatching {
        val error = json.parseToJsonElement(peekBody(8L * 1024).string()).jsonObject
        (error["retry-after"] as? JsonPrimitive)?.doubleOrNull
    }.getOrNull()
    return listOfNotNull(seconds, header("Retry-After")?.toDoubleOrNull())
        .filter { it.isFinite() && it >= 0 }.maxOrNull()?.let { kotlin.math.ceil(it * 1000).toLong() }
}

private suspend fun Call.awaitReply(): ApiResponse = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(ChatFailure(
            (e as? UploadException)?.problem ?: Problem.Network))
        override fun onResponse(call: Call, response: Response) {
            response.use {
                if (!it.isSuccessful) {
                    if (it.code == 400 && call.request().method == "PATCH" && call.request().url.encodedPath.startsWith("/api/v1/messages/")) {
                        val deadline = runCatching { moveDeadline(json.parseToJsonElement(it.body.string()).jsonObject) }.getOrNull()
                        continuation.resumeWithException(deadline ?: ChatFailure(Problem.Server))
                        return
                    }
                    if (call.request().method == "POST" && call.request().url.encodedPath == "/api/v1/messages" && it.code in listOf(400, 409)) {
                        val code = runCatching { json.parseToJsonElement(it.body.string()).jsonObject.string("code") }.getOrNull()
                        val problem = when (code) {
                            "IDEMPOTENCY_KEY_IN_USE" -> Problem.SendPending
                            "STREAM_DOES_NOT_EXIST" -> Problem.MissingChannel
                            "STREAM_WILDCARD_MENTION_NOT_ALLOWED", "TOPIC_WILDCARD_MENTION_NOT_ALLOWED" -> Problem.BroadcastDenied
                            else -> Problem.Rejected
                        }
                        continuation.resumeWithException(ChatFailure(problem))
                        return
                    }
                    // This endpoint can report partial success with HTTP 400.
                    if (it.code == 400 && call.request().method == "POST" && call.request().url.encodedPath == "/api/v1/invites") {
                        val rejection = runCatching { invitationRejection(json.parseToJsonElement(it.body.string()).jsonObject) }.getOrNull()
                        continuation.resumeWithException(rejection ?: ChatFailure(Problem.Server))
                        return
                    }
                    if (it.code == 400 && call.request().url.encodedPath == "/api/v1/events") {
                        val expired = runCatching {
                            json.parseToJsonElement(it.body.string()).jsonObject["code"]?.jsonPrimitive?.content == "BAD_EVENT_QUEUE_ID"
                        }.getOrDefault(false)
                        if (expired) {
                            continuation.resumeWithException(ExpiredQueue())
                            return
                        }
                    }
                    val problem = when (it.code) {
                        400 -> when (call.request().url.encodedPath) {
                            "/api/v1/server_settings" -> Problem.Address
                            "/api/v1/fetch_api_key", "/api/v1/jwt/fetch_api_key" -> Problem.Credentials
                            "/api/v1/users" -> if (call.request().method == "POST") Problem.Rejected else Problem.Server
                            "/api/v1/mobile_push/e2ee/test_notification" -> runCatching {
                                val code = json.parseToJsonElement(it.body.string()).jsonObject.string("code")
                                if (code == "NO_ACTIVE_PUSH_DEVICE") Problem.Rejected else Problem.Server
                            }.getOrDefault(Problem.Server)
                            "/api/v1/users/me" -> if (call.request().method != "DELETE") Problem.Server else runCatching {
                                val error = json.parseToJsonElement(it.body.string()).jsonObject
                                if (error.string("code") != "CANNOT_DEACTIVATE_LAST_USER") Problem.Server
                                else when ((error["is_last_owner"] as? JsonPrimitive)?.booleanOrNull) {
                                    true -> Problem.LastOwner
                                    false -> Problem.LastUser
                                    null -> Problem.Server
                                }
                            }.getOrDefault(Problem.Server)
                            else -> Problem.Server
                        }
                        401 -> Problem.Credentials
                        403 -> when (call.request().url.encodedPath) {
                            "/api/v1/fetch_api_key", "/api/v1/jwt/fetch_api_key" -> Problem.Credentials
                            else -> Problem.Forbidden
                        }
                        404, 410 -> if (call.request().method != "POST" && call.request().url.encodedPath.startsWith("/api/v1/tus/"))
                            Problem.UploadLost else Problem.Server
                        413 -> if (call.request().url.encodedPath == "/api/v1/user_uploads" ||
                            call.request().url.encodedPath.startsWith("/api/v1/tus/")) Problem.UploadSize else Problem.Server
                        429 -> Problem.RateLimit
                        else -> Problem.Server
                    }
                    continuation.resumeWithException(ChatFailure(problem, if (it.code == 429) it.retryInMillis() else null))
                    return
                }
                try {
                    continuation.resume(ApiResponse(it.code, it.headers, it.body.string()))
                } catch (e: IOException) {
                    onFailure(call, e)
                }
            }
        }
    })
}

internal suspend fun Api.alertActions(userId: Long): AlertActionStore {
    val profile = verifyUser(userId)
    val me = profile.person()
    val client = ZulipClient(this, me, requireNotNull(account).origin.removePrefix("https://"), profile.bot, profile.accountKind)
    return AlertActionStore(client, this::alertAccess, { target, muted -> alertConversation(me, target, muted) },
        { chat, id, authorize -> markThrough(chat, me, id, authorize) })
}

@Serializable private data class LinkedMessage(val message: WireMessage)

private class ZulipClient(
    private val api: Api,
    override val me: Person,
    override val organization: String,
    bot: Boolean,
    override val myKind: AccountKind?,
) : ChatClient, EchoClient, MessageClient by MessageApi(api), ComposerClient by ComposerApi(api), DownloadClient by DownloadApi(api),
    CloudConversionClient by CloudConversionApi(api, me.id),
    LibraryClient by LibraryApi(api, me), ScheduleClient by ScheduleApi(api, me), TopicClient by TopicApi(api),
    ChannelClient by ChannelApi(api, me), AvailabilityClient by AvailabilityApi(api), ProfileClient by ProfileApi(api), AccountClient by AccountApi(api, bot),
    GroupClient by GroupApi(api), ViewClient by ViewApi(api), FolderClient by FolderApi(api), EmojiClient by EmojiApi(api, me.id),
    InvitationClient by InvitationApi(api), LinkifierClient by LinkifierApi(api), ExportClient by ExportApi(api), PushClient by PushApi(api) {
    override suspend fun people() = api.get<Members>("users").members.filter { it.active }.map(User::person)
    override suspend fun mentionPeople() = api.mentionPeople()
    override suspend fun peopleById(ids: Set<Long>): List<Person> {
        if (api.featureLevel < 384) return super.peopleById(ids)
        return organizationUsersById(ids).map(OrganizationUser::person)
    }
    override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
        if (api.featureLevel < 384) return super.organizationUsersById(ids)
        return ids.chunked(100).flatMap { batch ->
            api.get<Members>("users", mapOf("user_ids" to json.encodeToString(batch))).members.filter { it.id in batch }.map(User::entry)
        }
    }
    override suspend fun organizationUsers() = api.get<Members>("users").members.map(User::entry)
    override suspend fun organizationDefaults() = api.organizationDefaults()
    override suspend fun permissionCatalog() = api.permissionCatalog(me.id)
    override suspend fun planAccess(level: Int) = api.planAccess(me.id, level)
    override suspend fun usageHistory(chart: UsageChart) = api.usageHistory(chart)
    override suspend fun deactivateOrganization(days: Int?) {
        require(days == null || days >= 0)
        api.post("realm/deactivate", mapOf("deletion_delay_days" to days.toString())).requireApplied()
    }
    override suspend fun domains() = api.get<DomainResponse>("realm/domains").snapshot()
    override suspend fun changeJoining(change: JoinChange) = api.changeJoining(change)
    override suspend fun exportConsents(): List<ExportConsent> {
        if (api.featureLevel < 295) throw ChatFailure(Problem.Forbidden)
        return api.get<ExportConsentResponse>("export/realm/consents").snapshot()
    }
    override suspend fun setOrganizationRetention(value: MessageRetention) = api.setOrganizationRetention(value)
    override suspend fun setOrganizationLanguage(value: Setting.Language) = api.setOrganizationLanguage(value)
    override suspend fun setCallPolicy(before: CallPolicy, next: CallPolicy) = api.updateOrganization(before.fields(next))
    override suspend fun moderationChannels(level: Int): List<Channel> {
        require(level >= Moderation.LEVEL)
        return api.get<Streams>("streams", activeChannelFields(level)).streams
            .filter { it.private && !it.webPublic && !it.archived }.map(Stream::channel)
    }
    override suspend fun setModerationChannel(channel: Channel?, level: Int) {
        require(level >= Moderation.LEVEL && (channel == null || channel.private && channel.id > 0))
        api.updateOrganization(mapOf("moderation_request_channel_id" to (channel?.id ?: -1L).toString()))
    }
    override suspend fun noticeChannels(level: Int): List<NoticeChannel> {
        require(level >= Announcement.Channels.level)
        return api.get<NoticeDirectory>("streams", activeChannelFields(level)).active()
    }
    override suspend fun setAnnouncement(kind: Announcement, next: NoticeChannel?, level: Int) {
        require(level >= kind.level && (next == null || next.channel.id > 0 && !(next.channel.private && next.webPublic)))
        api.updateOrganization(mapOf(kind.property to (next?.channel?.id ?: -1L).toString()))
    }
    override suspend fun setChannelEvents(enabled: Boolean, level: Int) {
        require(level >= AutomatedNotices.EVENTS_LEVEL)
        api.updateOrganization(mapOf(CHANNEL_EVENTS to enabled.toString()))
    }
    override suspend fun setNotificationPolicy(before: NotificationPolicy, next: NotificationPolicy, level: Int) {
        require(before == before.supported(level))
        val field = when (requireNotNull(before.change(next))) {
            NotificationPolicy.Field.Digests -> DIGESTS to next.digests.toString()
            NotificationPolicy.Field.Day -> DIGEST_DAY to (requireNotNull(next.day).value - 1).toString()
            NotificationPolicy.Field.EmailContent -> EMAIL_CONTENT to next.emailContent.toString()
            NotificationPolicy.Field.EncryptedPush -> ENCRYPTED_PUSH to next.encryptedPush.toString()
        }
        api.updateOrganization(mapOf(field))
    }
    override suspend fun setGifRating(policy: GifPolicy, rating: GifRating, level: Int) {
        require(level >= 55 && rating != policy.current)
        api.updateOrganization(mapOf(gifField(level) to policy.ids.getValue(rating).toString()))
    }
    override suspend fun setOrganizationProfile(before: OrganizationProfile, next: OrganizationProfile) = api.updateProfile(before, next)
    override suspend fun setOrganizationImage(kind: OrganizationImage, png: ByteArray?) = api.setOrganizationImage(kind, png)
    override suspend fun setDefaultAvatar(value: DefaultAvatar, level: Int) {
        require(level >= DefaultAvatar.LEVEL)
        api.updateOrganization(mapOf("default_avatar_source" to value.code))
    }
    override suspend fun setIdentityRule(rule: IdentityRule, enabled: Boolean, level: Int) {
        require(level >= rule.level)
        api.updateOrganization(mapOf(rule.property to enabled.toString()))
    }
    override suspend fun setMessageSetting(before: MessageSettings, change: MessageSetting, level: Int) =
        api.setMessageSetting(before, change, level)
    override suspend fun setPreviews(before: PreviewSettings, next: PreviewSettings, level: Int) {
        require(before.allows(next))
        val field = when {
            before.images != next.images -> "inline_image_preview" to next.images.toString()
            before.websites != next.websites -> "inline_url_embed_preview" to next.websites.toString()
            else -> {
                require(level >= 469)
                "media_preview_size" to requireNotNull(next.size).percent.toString()
            }
        }
        api.updateOrganization(mapOf(field))
    }
    override suspend fun setSignInMethods(enabled: Map<String, Boolean>) = api.setSignInMethods(enabled)
    override suspend fun setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission) =
        api.setOrganizationPermission(rule, old, value)
    override suspend fun setWaitingPeriod(days: Int) {
        require(days >= 0)
        api.updateOrganization(mapOf(WAITING_PERIOD to days.toString()))
    }
    override suspend fun webPublicChannels() = api.get<PublicChannels>("streams", mapOf(
        "include_public" to "true", "include_subscribed" to "false", "exclude_archived" to "false")).webPublic()
    override suspend fun setWebAccess(enabled: Boolean) = api.updateOrganization(mapOf(SPECTATOR_ACCESS to enabled.toString()))
    override suspend fun setGuestSetting(setting: GuestSetting, enabled: Boolean) {
        if (api.featureLevel < setting.level) throw ChatFailure(Problem.Forbidden)
        api.updateOrganization(mapOf(setting.field to enabled.toString()))
    }
    override suspend fun customFields() = api.customFields()
    override suspend fun changeCustomFields(change: FieldChange, level: Int) = api.changeCustomFields(change, level)
    override suspend fun changeCodeSettings(change: CodeChange) = api.changeCodeSettings(change)
    override suspend fun setOrganizationPrivacy(setting: OrganizationPrivacy, value: Boolean) = api.setOrganizationPrivacy(setting, value)
    override suspend fun setUserDefault(key: Preference, value: Setting) = api.setUserDefault(key, value)
    override suspend fun resetPreference(key: Preference, value: Setting, ids: List<Long>, preserve: Boolean) =
        api.resetPreference(key, value, ids, preserve)
    override suspend fun setWelcome(changes: WelcomeSettings) = api.setWelcome(changes)
    override suspend fun sendWelcomeTest(text: String) = api.sendWelcomeTest(text)
    override suspend fun welcomeTestBody(id: Long): MessageBody {
        val message = linkedMessage(id)
        if (message.conversation !is Conversation.Direct) throw ChatFailure(Problem.Server)
        return message.body
    }
    override suspend fun subscriptionUsers(id: Long) = if (api.featureLevel in 1..383) super.subscriptionUsers(id)
        else api.get<Members>("users", mapOf("user_ids" to json.encodeToString(listOf(me.id, id)))).members.map(User::entry)
    override suspend fun updateUser(id: Long, change: UserMutation) = api.updateUser(id, change)
    override suspend fun botKey(id: Long, regenerate: Boolean) = api.botKey(id, regenerate)
    override suspend fun createBot(input: NewBot) = api.createBot(input)
    override suspend fun createUser(input: NewMember, password: String) = api.createUser(input, password)
    override suspend fun webhook(id: Long) = api.webhooks(setOf(id)).getValue(id)
    override suspend fun webhooks(ids: Set<Long>) = api.webhooks(ids)
    override suspend fun embeddedBot(id: Long) = api.embeddedBot(id)
    override suspend fun updateEmbeddedBot(before: EmbeddedSnapshot, field: String, value: String) = api.updateEmbeddedBot(before, field, value)
    override suspend fun integrations(bot: OrganizationUser) = api.integrations(me.id, bot)
    override suspend fun integrationUrl(id: Long, form: IntegrationForm) = form.url(webOrigin, botKey(id, false))
    override suspend fun messageConversation(id: Long) = linkedMessage(id).conversation
    override suspend fun editSource(id: Long): MessageInfo.Source {
        // Validate the audience and Markdown from the same snapshot, including general chat.
        val raw = api.get<LinkedMessage>("messages/$id", mapOf("allow_empty_topic_name" to "true", "apply_markdown" to "false")).message
        if (raw.id != id || raw.contentType != "text/x-markdown") throw ChatFailure(Problem.Server)
        if (raw.senderId != me.id || raw.widget() != null) throw ChatFailure(Problem.Forbidden)
        return MessageInfo.Source(raw.content, raw.conversation(me).key)
    }

    private suspend fun linkedMessage(id: Long): Message {
        val result = api.get<LinkedMessage>("messages/$id", mapOf("allow_empty_topic_name" to "true", "apply_markdown" to "true"))
        if (result.message.id != id) throw ChatFailure(Problem.Server)
        return result.message.message(me)
    }
    override suspend fun topics(channel: Channel) = api.get<Topics>("users/me/${channel.id}/topics",
        mapOf("allow_empty_topic_name" to "true")).topics.map { Topic(it.name, it.maxId) }

    override fun changes() = api.eventChanges(me)
    override suspend fun createCall(options: CallOptions, name: String, voice: Boolean) = api.createCall(options, name, voice)
    override suspend fun alertWords() = api.get<AlertList>("users/me/alert_words").words
    override suspend fun changeAlertWord(word: String, add: Boolean) = api.form<AlertList>(
        if (add) "POST" else "DELETE", "users/me/alert_words", mapOf("alert_words" to json.encodeToString(listOf(word))),
    ).words
    override suspend fun muteUser(id: Long, mute: Boolean) {
        api.form<JsonObject>(if (mute) "POST" else "DELETE", "users/me/muted_users/$id", emptyMap())
    }
    override suspend fun typing(target: TypingTarget, start: Boolean) = api.sendTyping(target, start)
    override suspend fun setPreference(key: Preference, value: Setting) = api.setPreference(key, value)
    override suspend fun setPrivacy(setting: Privacy, value: Boolean) {
        val result = api.form<JsonObject>("PATCH", "settings", mapOf(setting.property to value.toString()))
        if (!result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty()) throw ChatFailure(Problem.Server)
    }

    private fun messageQuery(feed: Feed, position: Position, limit: Int): Map<String, String> {
        val (anchor, before, after) = when (position) {
            Position.Latest -> Triple("newest", limit, 0)
            Position.Oldest -> Triple("oldest", 0, limit)
            Position.FirstUnread -> Triple("first_unread", limit / 2, limit / 2)
            is Position.Date -> Triple("date", limit / 2, limit / 2)
            is Position.Before -> Triple(position.id.toString(), limit, 0)
            is Position.After -> Triple(position.id.toString(), 0, limit)
            is Position.Around -> Triple(position.id.toString(), limit / 2, limit / 2)
        }
        val query = mutableMapOf(
            "anchor" to anchor, "num_before" to before.toString(), "num_after" to after.toString(),
            "include_anchor" to (position !is Position.Before && position !is Position.After).toString(),
            "allow_empty_topic_name" to "true", "apply_markdown" to "true", "narrow" to feed.narrow(me, api.featureLevel).toString(),
        )
        if (position is Position.Date) query["anchor_date"] = java.time.Instant.ofEpochSecond(position.at).toString()
        return query
    }

    override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
        val searching = feed is Feed.Results && feed.query.terms.any { it.operator == "search" }
        return api.get<Messages>("messages", messageQuery(feed, position, limit)).page(me, searching)
    }

    override suspend fun directDeletionPage(chat: Conversation.Direct, position: Position, limit: Int): Page =
        api.get<DirectDeletionPage>("messages", messageQuery(Feed.Chat(chat), position, limit)).page(chat, me)

    override suspend fun searchMatches(feed: Feed.Results, ids: Set<Long>) = api.searchMatches(feed, me, ids)

    override val supportsMessageIds get() = api.featureLevel >= 300

    override suspend fun messagesById(ids: Set<Long>): List<Message> {
        require(ids.size in 1..OfflineCopy.olderLimit && ids.all { it > 0 })
        if (!supportsMessageIds) throw ChatFailure(Problem.Server)
        val query = mutableMapOf("message_ids" to json.encodeToString(ids.sorted()), "apply_markdown" to "true")
        if (api.featureLevel >= 334) query["allow_empty_topic_name"] = "true"
        val result = api.get<SelectedMessages>("messages", query)
        if (result.result != "success" || result.ignored.isNotEmpty() || result.messages.size > ids.size) throw ChatFailure(Problem.Server)
        val remaining = ids.toMutableSet()
        return result.messages.map { row ->
            if (!remaining.remove(row.id)) throw ChatFailure(Problem.Server)
            row.message(me)
        }
    }

    override val echoQueue get() = api.echoQueue.value

    override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID) = send(to, text, SendAttempt(requestId, null))

    override suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long {
        if (text.messageLength() !in 1..api.messageLimit) throw ChatFailure(Problem.Rejected)
        val fields = to.destination() + mapOf("content" to text, "read_by_sender" to "true")
        val echo = attempt.queue?.let { mapOf("queue_id" to it, "local_id" to attempt.id.toString()) }.orEmpty()
        val result = api.form<JsonObject>("POST", "messages", fields + echo, requestId = attempt.id)
        return (result["id"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
    }

    override suspend fun markRead(ids: List<Long>) = api.flags(ids, "read", true)
    override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) = api.markRange(feed, me, read, start)
    override suspend fun unstar(scope: StarScope) = api.unstar(scope, me)
}
