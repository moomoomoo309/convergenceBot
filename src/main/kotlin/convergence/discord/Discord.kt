package convergence.discord

import com.fasterxml.jackson.annotation.JsonIgnore
import convergence.*
import convergence.callbacks.*
import convergence.command.Alias
import convergence.command.ArgumentType
import convergence.command.parseCommand
import convergence.discord.DiscordProtocol.outgoingFromSimple
import convergence.discord.DiscordProtocol.own
import convergence.discord.DiscordProtocol.sendMessage
import convergence.discord.MessageListener.forwardedMessages
import convergence.discord.calendar.registerCalendarCommands
import convergence.model.*
import convergence.protocol.*
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.JDABuilder
import net.dv8tion.jda.api.OnlineStatus
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.emoji.Emoji
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.interactions.InteractionContextType
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.Commands
import net.dv8tion.jda.api.interactions.commands.build.OptionData
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.FileUpload
import net.dv8tion.jda.api.utils.MemberCachePolicy
import net.dv8tion.jda.api.utils.cache.CacheFlag
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder
import net.dv8tion.jda.api.utils.messages.MessageCreateData
import org.apache.http.auth.AuthScope
import org.apache.http.auth.UsernamePasswordCredentials
import org.apache.http.client.methods.HttpPut
import org.apache.http.entity.ByteArrayEntity
import org.apache.http.entity.ContentType
import org.apache.http.impl.client.BasicCredentialsProvider
import org.apache.http.impl.client.CloseableHttpClient
import org.apache.http.impl.client.HttpClients
import org.apache.http.util.EntityUtils
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract
import kotlin.math.min

lateinit var jda: JDA

val discordLogger: Logger = LoggerFactory.getLogger("convergence.discord")

interface DiscordObject {
    val id: Long
}
typealias DUser = net.dv8tion.jda.api.entities.User
typealias DCustomEmoji = net.dv8tion.jda.api.entities.emoji.CustomEmoji

class DiscordAvailability(val status: OnlineStatus): Availability(status.name)
class DiscordServer(name: String, val guild: Guild): Server<DiscordProtocol>(name, DiscordProtocol) {
    constructor(guild: Guild): this(guild.name, guild)
    constructor(id: Long): this(
        jda.getGuildById(id)
            ?: throw IllegalArgumentException("No guild found with ID $id")
    )

    override fun compareTo(other: Server<*>): Int {
        if (other !is DiscordServer) {
            return name.compareTo(other.name)
        }
        return guild.idLong.compareTo(other.guild.idLong)
    }

    override fun toKey() = "DiscordServer(${guild.idLong})"
}

val serverCache = mutableMapOf<Long, DiscordServer>()

class DiscordChat(name: String, override val id: Long, @JsonIgnore val channel: GuildMessageChannel):
    Chat<DiscordProtocol>(DiscordProtocol, name), DiscordObject, HasServer<DiscordServer> {
    constructor(channel: GuildMessageChannel): this(channel.name, channel.idLong, channel)
    constructor(message: Message): this(message.channel.asGuildMessageChannel())
    constructor(id: Long): this(
        jda.getGuildChannelById(id) as? GuildMessageChannel
            ?: throw IllegalArgumentException("No guild message channel found with ID $id")
    )
    constructor(msgEvent: MessageReceivedEvent): this(msgEvent.message)

    override val server = serverCache.getOrPut(channel.guild.idLong) { DiscordServer(channel.guild) }

    override fun hashCode() = id.hashCode()
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscordChat) return false

        if (id != other.id) return false

        return true
    }

    override fun toKey() = "DiscordChat($id)"

    override fun toString(): String =
        "DiscordChat(${(channel as? GuildChannel)?.guild?.name ?: ""}#${channel.name})"
}

class DiscordMessageHistory(val msg: Message, override val id: Long):
    MessageHistory<DiscordIncomingMessage>(DiscordIncomingMessage(msg), msg.timeCreated, DiscordUser(msg.author)),
    DiscordObject {
    constructor(msg: Message): this(msg, msg.idLong)
}

class DiscordUser(val name: String, override val id: Long, val author: DUser):
    User<DiscordProtocol>(DiscordProtocol), DiscordObject {

    constructor(msgEvent: MessageReceivedEvent): this(msgEvent.author)
    constructor(id: Long): this(jda.getUserById(id) ?: jda.retrieveUserById(id).submit().join())
    constructor(author: DUser): this(author.name, author.idLong, author)
    constructor(author: Member): this(author.user)

    override fun toKey() = "DiscordUser($id)"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscordUser) return false

        if (id != other.id) return false

        return true
    }

    override fun hashCode(): Int {
        return id.hashCode()
    }

    fun getNickname(chat: Chat<*>) = DiscordProtocol.getUserNicknameFor(chat, this)

    override fun displayName() = name
    override fun toString(): String = "DiscordUser($name)"
}

class DiscordRole(val role: net.dv8tion.jda.api.entities.Role) : Role(role.name) {
    val id: Long get() = role.idLong

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscordRole) return false
        return id == other.id
    }

    override fun hashCode() = id.hashCode()
    override fun toString() = "DiscordRole($name)"
}

data class DiscordEmoji(
    override val url: String,
    override val name: String,
    val emoji: DCustomEmoji,
    override val id: Long
): CustomEmoji(url, name), DiscordObject {
    constructor(emoji: DCustomEmoji): this(emoji.imageUrl, emoji.name, emoji, emoji.idLong)

    override fun asString() = emoji.formatted
}

val formatMap = mapOf(
    Format.code to Pair("```", "```"),
    Format.monospace to Pair("`", "`"),
    Format.underline to Pair("__", "__"),
    Format.bold to Pair("**", "**"),
    Format.italics to Pair("*", "*"),
    Format.strikethrough to Pair("~~", "~~"),
    Format.spoiler to Pair("||", "||")
)

class DiscordImage(val image: Message.Attachment): Image() {
    override fun getURL() = URI(image.url)
    override fun getStream(): InputStream = image.proxy.download().get()
}

private val webdavClient: CloseableHttpClient by lazy {
    val credentials = BasicCredentialsProvider().apply {
        setCredentials(AuthScope.ANY, UsernamePasswordCredentials("bot", nextcloudPassword ?: ""))
    }
    HttpClients.custom().setDefaultCredentialsProvider(credentials).build()
}

fun uploadImage(discordURL: URI, uploadURL: URI?, filename: String) {
    if (uploadURL == null)
        return
    val connection = discordURL.toURL().openConnection()
    val encoding = connection.contentEncoding
    val content = connection.getInputStream().readAllBytes()
    val put = HttpPut(uploadURL.toString() + "/" + URLEncoder.encode(filename, "UTF8")).apply {
        entity = ByteArrayEntity(content, encoding?.let { ContentType.create(it) })
    }
    webdavClient.execute(put).use { it.entity?.let(EntityUtils::consumeQuietly) }
}

class DiscordOutgoingMessage(val data: MessageCreateData): OutgoingMessage() {
    constructor(msg: String): this(
        MessageCreateBuilder()
            .setContent(msg)
            .build()
    )

    override fun toSimple(): SimpleOutgoingMessage {
        return SimpleOutgoingMessage(data.content)
    }
}

class DiscordIncomingMessage(val data: Message): IncomingMessage<DiscordOutgoingMessage>() {
    override fun toSimple(): SimpleIncomingMessage {
        return SimpleIncomingMessage(data.contentRaw)
    }

    override fun toOutgoing(): DiscordOutgoingMessage {
        return DiscordOutgoingMessage(
            try {
                MessageCreateBuilder.fromMessage(data)
                    .build()
            } catch(_: IllegalStateException) {
                MessageCreateBuilder().build()
            }
        )
    }
}

fun ArgumentType.toDiscord() = when(this) {
    ArgumentType.NUMBER -> OptionType.NUMBER
    ArgumentType.STRING -> OptionType.STRING
    ArgumentType.INTEGER -> OptionType.INTEGER
    ArgumentType.BOOLEAN -> OptionType.BOOLEAN
}

object DiscordProtocol: Protocol<DiscordChat, DiscordUser, DiscordIncomingMessage, DiscordOutgoingMessage>("Discord"),
    CanFormatMessages, HasNicknames<DiscordChat, DiscordUser>, HasImages<DiscordChat, DiscordUser>,
    CanMentionUsers<DiscordChat, DiscordUser, DiscordIncomingMessage>,
    HasMessageHistory<DiscordChat, DiscordUser, DiscordIncomingMessage>,
    CanEditOtherMessages<DiscordChat, DiscordUser, DiscordIncomingMessage, DiscordOutgoingMessage>,
    HasUserAvailability<DiscordChat, DiscordUser>, HasCustomEmoji<DiscordChat>,
    HasServers<DiscordServer>, HasReactions<DiscordChat, DiscordUser, DiscordIncomingMessage>,
    HasRoles<DiscordRole> {
    override val changedNicknameEvent = ChangedNicknameEvent<DiscordChat, DiscordUser>()
    override val receivedImagesEvent = ReceivedImagesEvent<DiscordChat, DiscordUser>()
    override val mentionedUsersEvent = MentionedUserEvent<DiscordChat, DiscordUser, DiscordIncomingMessage>()
    override val editedMessageEvent = EditMessageEvent<DiscordUser>()
    override val changedAvailabilityEvent = ChangedAvailabilityEvent<DiscordChat, DiscordUser>()
    override val reactionChangedEvent = ReactionChangedEvent<DiscordChat, DiscordUser, DiscordIncomingMessage>()

    override fun init() {
        discordLogger.info("Discord Plugin initialized.")
        jda = try {
            val it = JDABuilder
                .create(
                    setOf(
                        GatewayIntent.GUILD_PRESENCES,
                        GatewayIntent.GUILD_MESSAGE_TYPING,
                        GatewayIntent.GUILD_MESSAGE_REACTIONS,
                        GatewayIntent.GUILD_MESSAGES,
                        GatewayIntent.GUILD_MEMBERS,
                        GatewayIntent.GUILD_EXPRESSIONS,
                        GatewayIntent.DIRECT_MESSAGE_TYPING,
                        GatewayIntent.DIRECT_MESSAGE_REACTIONS,
                        GatewayIntent.DIRECT_MESSAGES,
                        GatewayIntent.MESSAGE_CONTENT,
                        GatewayIntent.SCHEDULED_EVENTS
                    )
                )
                .setToken(Files.readString(convergencePath.resolve("discordToken")).trim())
                .setMemberCachePolicy(MemberCachePolicy.DEFAULT)
                .disableCache(CacheFlag.VOICE_STATE)
            it.build()
        } catch(_: FileNotFoundException) {
            discordLogger.error("You need to put your discord token in $convergencePath/discordToken!")
            return
        } catch(e: Exception) {
            discordLogger.error("Failed to initialize JDA! Exception: ", e)
            return
        }
        registerDiscordCommands()
        registerCalendarCommands()
        tryRegisterFratCommands()
        discordLogger.info("JDA Initialized.")
        jda.awaitReady()
        jda.addEventListener(MessageListener)
        receivedImagesEvent.register(::imageUploadChannelHandler)
        reactionChangedEvent.register(::reactionChannelHandler)
    }

    override fun configLoaded() {
        jda.guilds.forEach { guild ->
            val slashCommands = guild.updateCommands()
            slashCommands.addCommands(
                listOf(bot.commands[DiscordProtocol]!!, bot.commands[UniversalProtocol]!!)
                    .flatMap { commandMap ->
                        commandMap.map { (name, command) ->
                            Commands.slash(name.lowercase(), command.helpText.take(100))
                                .setContexts(InteractionContextType.GUILD)
                                .addOptions(
                                    command.argSpecs.map {
                                        OptionData(it.type.toDiscord(), it.name.lowercase(), it.name, !it.optional)
                                    }
                                )
                        }
                    }
            ).queue()
        }
    }

    override fun aliasCreated(alias: Alias) {
        val slashCommands = when(alias.scope) {
            is DiscordServer -> alias.scope
            is DiscordChat -> alias.scope.server
            else -> return
        }.guild.updateCommands()
        val startIndex = min(alias.args.size, alias.command.argSpecs.size)
        slashCommands.addCommands(
            Commands.slash(
                alias.name.lowercase(),
                "Alias that runs ${alias.command.name} with these arguments: ${alias.args}".take(100)
            )
                .setContexts(InteractionContextType.GUILD)
                .addOptions(alias.command.argSpecs.subList(startIndex, alias.command.argSpecs.size).map {
                    OptionData(it.type.toDiscord(), it.name.lowercase(), it.name, !it.optional)
                })
        ).queue()
    }

    @JsonIgnore
    override val supportedFormats = formatMap.keys

    override fun userFromKey(key: String): DiscordUser? {
        if (key.startsWith("DiscordUser("))
            return DiscordUser(key.substringBetween("DiscordUser(", ")").toLong())
        return null
    }

    override fun commandScopeFromKey(key: String): CommandScope? {
        if (!key.startsWith(this.name))
            return null
        val scopeType = key.substringBetween(this.name, "(")
        return when(scopeType) {
            "Chat" -> {
                val id = key.substringBetween("(", ")").toLongOrNull() ?: return null
                protocolChatCache[id] ?: DiscordChat(
                    jda.getGuildChannelById(id) as? GuildMessageChannel ?: return null
                ).also { chat ->
                    protocolChatCache[id] = chat
                }
            }

            "Server" -> {
                val id = key.substringBetween("(", ")").toLongOrNull() ?: return null
                protocolServerCache[id] ?: DiscordServer(
                    jda.getGuildById(id) ?: return null
                ).also { server ->
                    protocolServerCache[id] = server
                }
            }

            else -> null
        }

    }

    override fun getUserNickname(chat: DiscordChat, user: DiscordUser): String? {
        if (chat.channel is TextChannel)
            return (chat.channel.guild.getMember(user.author) ?:
                chat.channel.guild.retrieveMember(user.author).submit().join())?.nickname
        return null
    }

    override fun getBotNickname(chat: DiscordChat): String? = getUserNickname(chat, getBot(chat))

    override fun setUserNickname(chat: DiscordChat, user: DiscordUser, newName: String): String? {
        val guild = chat.server.guild
        guild.modifyNickname(guild.getMember(user.author)
            ?: guild.retrieveMember(user.author).submit().join()
            ?: return "User not in this server", newName
        ).submit().join()
        return null
    }

    override fun setBotNickname(chat: DiscordChat, newName: String): String? {
        val user = getBot(chat)
        val guild = chat.server.guild
        guild.modifyNickname(
            guild.getMember(user.author)
            ?: guild.retrieveMember(user.author).submit().join()
            ?: return "Bot not in this server", newName
        ).submit().join()
        return null
    }


    override fun sendImages(
        chat: DiscordChat,
        sender: DiscordUser,
        message: OutgoingMessage,
        vararg images: Image
    ): Boolean {
        if (!images.isArrayOf<DiscordImage>()) return false
        @Suppress("UNCHECKED_CAST", "KotlinConstantConditions")
        val discordImages = images as Array<DiscordImage>
        return try {
            when(message) {
                is DiscordOutgoingMessage -> chat.channel.sendMessage(message.data).queue()
                else -> chat.channel.sendMessage(
                    MessageCreateBuilder()
                        .addFiles(discordImages.map {
                            FileUpload.fromStreamSupplier(it.image.fileName) {
                                it.image.proxy.download().join()
                            }
                        })
                        .setContent(message.toSimple().text)
                        .build()
                ).queue()
            }
            true
        } catch(e: Exception) {
            discordLogger.error("Failed to send images! Exception: ", e)
            false
        }
    }

    override fun editMessage(
        message: MessageHistory<DiscordIncomingMessage>,
        oldMessage: DiscordIncomingMessage,
        sender: DiscordUser,
        newMessage: DiscordOutgoingMessage
    ) {
        if (message is DiscordMessageHistory)
            message.msg.editMessage(newMessage.toSimple().text).queue()
    }

    override fun getMessages(
        chat: DiscordChat,
        since: OffsetDateTime?,
        until: OffsetDateTime?
    ): List<DiscordMessageHistory> {
        if (since != null && until != null && since.isAfter(until))
            return emptyList()
        val history = chat.channel.history

        repeat(10) { // Get the last 1000 messages, 100 at a time.
            history.retrievePast(100)
            if (since != null && history.retrievedHistory.last().timeCreated.isBefore(since)) {
                if (until == null) {
                    for ((i2, msg) in history.retrievedHistory.withIndex())
                        if (msg.timeCreated.isAfter(since))
                            return history.retrievedHistory.subList(i2, history.size())
                                .map { DiscordMessageHistory(it) }
                } else {
                    var startIndex = 0
                    for ((i2, msg) in history.retrievedHistory.withIndex()) {
                        if (msg.timeCreated.isAfter(since))
                            startIndex = i2
                        if (msg.timeCreated.isAfter(until))
                            return history.retrievedHistory.subList(startIndex, i2)
                                .map { DiscordMessageHistory(it) }
                    }
                    if (history.retrievedHistory.first().timeCreated.isAfter(since))
                        return history.retrievedHistory.map { DiscordMessageHistory(it) }
                    return emptyList()
                }
            }
        }
        return history.retrievedHistory.map { DiscordMessageHistory(it) }
    }

    override fun getUserMessages(
        chat: DiscordChat,
        user: DiscordUser,
        since: OffsetDateTime?,
        until: OffsetDateTime?
    ): List<DiscordMessageHistory> {
        return getMessages(chat, since).filter { it.sender == user }
    }

    override fun getRoles(server: Server<*>): List<DiscordRole> {
        if (server !is DiscordServer) return emptyList()
        return server.guild.roles.map { DiscordRole(it) }
    }

    override fun getUserRoles(server: Server<*>, user: User<*>): List<DiscordRole> {
        if (server !is DiscordServer || user !is DiscordUser) return emptyList()
        val member = server.guild.getMember(user.author)
            ?: server.guild.retrieveMember(user.author).submit().join()
            ?: return emptyList()
        return member.roles.map { DiscordRole(it) }
    }

    override fun userHasRole(server: Server<*>, user: User<*>, role: DiscordRole): Boolean {
        if (server !is DiscordServer || user !is DiscordUser)
            return false
        val guild = server.guild
        val member = guild.getMember(user.author)
            ?: guild.retrieveMember(user.author).submit().join()
        return member?.roles?.contains(role.role) ?: false
    }

    override fun setBotAvailability(chat: DiscordChat, availability: Availability) {
        if (availability is DiscordAvailability)
            jda.presence.setPresence(availability.status, true)
    }

    override fun getUserAvailability(chat: DiscordChat, user: DiscordUser): DiscordAvailability {
        if (chat.channel is TextChannel) {
            val member = chat.channel.guild.getMember(user.author)
                ?: chat.channel.guild.retrieveMember(user.author).submit().join()
                ?: return DiscordAvailability(OnlineStatus.UNKNOWN)
            return DiscordAvailability(member.onlineStatus)
        }
        return DiscordAvailability(OnlineStatus.UNKNOWN)
    }

    override fun getDelimiters(format: Format): Pair<String, String>? = formatMap[format]
    override fun getEmojis(chat: DiscordChat): List<DiscordEmoji> = jda.emojis.map { DiscordEmoji(it) }
    override fun sendMessage(chat: DiscordChat, message: DiscordOutgoingMessage): Boolean {
        if (message.data.content.isEmpty() && message.data.files.isEmpty() &&
            message.data.embeds.isEmpty())
            return true
        return try {
            chat.channel.sendMessage(message.data).queue()
            true
        } catch(e: Exception) {
            discordLogger.error("Failed to send message, exception: ", e)
            false
        }
    }

    override fun outgoingFromSimple(text: String) = DiscordOutgoingMessage(text.take(2000))

    override fun sendMessageTo(chat: Chat<*>, message: OutgoingMessage): Boolean {
        if (chat.protocol !== this) return false
        return sendMessage(own(chat), message as? DiscordOutgoingMessage ?: outgoingFromSimple(message.toSimple().text))
    }

    private val botUser: DiscordUser by lazy { DiscordUser(jda.selfUser) }
    override fun getBot(chat: DiscordChat): DiscordUser = botUser
    override fun getUserName(chat: DiscordChat, user: DiscordUser): String = user.name

    private val protocolServerCache = mutableMapOf<Long, DiscordServer>()
    override fun getServers(): List<DiscordServer> = jda.guilds.map {
        getServer(it.idLong)!!
    }

    @OptIn(ExperimentalContracts::class)
    fun getServer(id: Long?): DiscordServer? {
        contract {
            this.returns(null) implies (id is Nothing?)
            this.returnsNotNull() implies (id is Long)
        }
        return protocolServerCache[id] ?: DiscordServer(id ?: return null).also { server ->
            protocolServerCache[id] = server
        }
    }

    private val protocolChatCache = mutableMapOf<Long, DiscordChat>()
    override fun getChats(): List<DiscordChat> = jda.textChannels.map {
        getChat(it.idLong)!!
    }

    @OptIn(ExperimentalContracts::class)
    fun getChat(id: Long?): DiscordChat? {
        contract {
            this.returns(null) implies (id is Nothing?)
            this.returnsNotNull() implies (id is Long)
        }
        return protocolChatCache[id] ?: DiscordChat(id ?: return null).also { chat ->
            protocolChatCache[id] = chat
        }
    }

    private val protocolUserCache = mutableMapOf<Long, DiscordUser>()
    override fun getUsers(): List<DiscordUser> = jda.users.map {
        getUser(it.idLong)!!
    }

    @OptIn(ExperimentalContracts::class)
    fun getUser(id: Long?): DiscordUser? {
        contract {
            this.returns(null) implies (id is Nothing?) // Returns null
            this.returnsNotNull() implies (id is Long) // If the id is not null, it does not return null
        }
        return protocolUserCache[id] ?: DiscordUser(id ?: return null).also { user ->
            protocolUserCache[id] = user
        }
    }

    override fun getUsers(chat: DiscordChat): List<DiscordUser> {
        val channel = chat.channel
        return channel.guild.members.map { protocolUserCache.getOrPut(it.user.idLong) { DiscordUser(it.user) } }
}

    override fun getChatName(chat: DiscordChat): String = chat.name
    override fun mention(chat: DiscordChat, users: List<DiscordUser>, message: OutgoingMessage?) {
        val mentions = users.joinToString(" ") { user ->
            user.author.asMention
        }
        sendMessage(chat, mentions + (message?.let { " ${it.toSimple().text}" } ?: ""))
    }

    val discordMentionRegex = Regex("^<@([0-9]{1,20})>$")
    override fun getUserFromMentionText(chat: DiscordChat, mention: String): DiscordUser? {
        val match = discordMentionRegex.matchEntire(mention)
        val discordId = match?.groupValues?.getOrNull(1) ?: return null
        return (jda.getUserById(discordId) ?: jda.retrieveUserById(discordId).submit().join())?.let { DiscordUser(it) }
    }

    override fun getMentions(message: DiscordIncomingMessage): List<DiscordUser> {
        return message.data.mentions.users.map {
            DiscordUser(it)
        }
    }

    override fun react(message: DiscordIncomingMessage, emoji: convergence.model.Emoji) {
        when(emoji) {
            is DiscordEmoji -> {
                message.data.addReaction(emoji.emoji)
            }
            is UnicodeEmoji -> {
                message.data.addReaction(Emoji.fromUnicode(emoji.emoji.name))
            }
            else -> return
        }.queue()
    }

    override fun unreact(message: DiscordIncomingMessage, emoji: convergence.model.Emoji) {
        when(emoji) {
            is DiscordEmoji -> {
                message.data.removeReaction(emoji.emoji)
            }
            is UnicodeEmoji -> {
                message.data.removeReaction(Emoji.fromUnicode(emoji.emoji.name))
            }
            else -> return
        }.queue()
    }

    override fun getReactions(message: DiscordIncomingMessage): Map<convergence.model.Emoji, Int> {
        return message.data.reactions.associate {
            if (it.emoji.type == Emoji.Type.CUSTOM)
                DiscordEmoji(it.emoji.asRich()) to it.count
            else
                UnicodeEmoji(it.emoji.name) to it.count
        }
    }
}

private fun forwardMessageToReactChannel(
    message: DiscordIncomingMessage,
    config: ReactConfig,
    server: DiscordServer,
    emoji: convergence.model.Emoji
) {
    if (message.data.idLong !in forwardedMessages.getOrDefault(
            server.guild.idLong,
            mutableSetOf()
        )
    ) {
        val member = (message.data.member ?: message.data.guild.retrieveMember(message.data.author).submit().join())
        config.destination.channel.sendMessage(MessageCreateBuilder().addContent(member.asMention).build()).queue()
        message.data.forwardTo(config.destination.channel).queue { fwd ->
            forwardedMessages.getOrPut(server.guild.idLong) { mutableSetOf() }.add(fwd.idLong)
            val discordEmoji =
                if (emoji is DiscordEmoji) emoji.emoji else Emoji.fromUnicode(emoji.asString())
            fwd.addReaction(discordEmoji).queue()
        }
    }
    forwardedMessages.getOrPut(server.guild.idLong) { mutableSetOf() }.add(message.data.idLong)
}

@Suppress("UNUSED_PARAMETER")
private fun imageUploadChannelHandler(
    chat: DiscordChat,
    sender: DiscordUser,
    message: IncomingMessage<*>,
    images: Array<out Image>
): Boolean {
    for (image in images) {
        if (image is DiscordImage && chat in settings.imageUploadChannels) {
            val uploadURL = settings.imageUploadChannels[chat]
            val timeCreated = image.image.timeCreated.format(DateTimeFormatter.ISO_INSTANT)
            val filename = image.image.fileName.substringBeforeLast(".")
            uploadImage(image.getURL(), uploadURL, "$filename-$timeCreated${image.image.fileExtension ?: ""}")
        }
    }
    return true
}

@Suppress("UNUSED_PARAMETER")
private fun reactionChannelHandler(
    sender: DiscordUser,
    chat: DiscordChat,
    message: DiscordIncomingMessage,
    emoji: convergence.model.Emoji,
    oldAmount: Int,
    newAmount: Int
): Boolean {
    if (emoji !is DiscordEmoji && emoji !is UnicodeEmoji) return false
    val server = chat.server
    val configs = settings.reactServers[server]?.filter {
        it.destination.channel.guild.idLong == chat.channel.guild.idLong
    } ?: return false
    if (configs.isEmpty())
        return false

    for (config in configs) {
        val neededScore = config.emojis[emoji.asString()] ?: continue
        if (newAmount == neededScore) {
            forwardMessageToReactChannel(message, config, server, emoji)
        }
    }
    return true
}

val mentionRegex = Regex("<@!?(\\d+)>")
object MessageListener: ListenerAdapter() {
    override fun onMessageReceived(event: MessageReceivedEvent) {
        val chat = DiscordChat(event)
        val sender = DiscordUser(event)
        val message = DiscordIncomingMessage(event.message)
        // If I just grab this from mentions.members, it's deduplicated. We have to pull it out manually.
        val mentionedMembers = mentionRegex.findAll(event.message.contentRaw)
            .map {
                event.guild.getMemberById(it.groupValues[1]) ?:
                    event.guild.retrieveMemberById(it.groupValues[1]).submit().join()
            }
            .toList()
        if (mentionedMembers.isNotEmpty())
            DiscordProtocol.mentionedUsers(
                chat,
                sender,
                DiscordIncomingMessage(event.message),
                mentionedMembers.map { DiscordUser(it) }
            )
        val images = event.message.attachments
            .filter { it.isImage }
            .map { DiscordImage(it) }
            .toTypedArray()
        if (images.isNotEmpty())
            DiscordProtocol.receivedImages(chat, sender, message, *images)
        DiscordProtocol.receivedMessage(chat, sender, message, images)
    }

    override fun onSlashCommandInteraction(event: SlashCommandInteractionEvent) {
        val chat = DiscordProtocol.getChats().firstOrNull { it.channel == event.guildChannel } ?: return
        val sender = DiscordProtocol.getUsers().firstOrNull { it.id == event.member!!.user.idLong } ?: return
        val commandDelimiter = settings.commandDelimiters[chat] ?:
            settings.commandDelimiters[chat.server] ?: DEFAULT_COMMAND_DELIMITER
        val commandWithArgs =
            parseCommand(chat, commandDelimiter + event.name + event.options.joinToString(" ", " ") { it.asString })
                ?: return
        val msg = commandWithArgs(chat, sender)
        val reply = (msg as? DiscordOutgoingMessage)?.data
            ?: DiscordOutgoingMessage(msg?.toSimple()?.text ?: "").data
        event.reply(reply).queue()
    }
    val forwardedMessages = mutableMapOf<Long, MutableSet<Long>>()

    override fun onMessageReactionRemove(event: MessageReactionRemoveEvent) {
        event.retrieveMessage().queue {
            val count = it.getReaction(event.reaction.emoji)?.count ?: return@queue
            DiscordProtocol.reactionChanged(
                DiscordProtocol.getUser(event.user?.idLong) ?: return@queue,
                DiscordChat(event.guildChannel),
                DiscordIncomingMessage(it),
                if (event.emoji.type == Emoji.Type.UNICODE)
                    UnicodeEmoji(event.emoji.name)
                else
                    DiscordEmoji(event.emoji as DCustomEmoji),
                count + 1,
                count
            )
        }

    }

    override fun onMessageReactionAdd(event: MessageReactionAddEvent) {
        event.retrieveMessage().queue {
            val count = it.getReaction(event.reaction.emoji)?.count ?: return@queue
            DiscordProtocol.reactionChanged(
                DiscordProtocol.getUser(event.user?.idLong) ?: return@queue,
                DiscordChat(event.guildChannel),
                DiscordIncomingMessage(it),
                if (event.emoji.type == Emoji.Type.UNICODE)
                    UnicodeEmoji(event.emoji.name)
                else
                    DiscordEmoji(event.emoji as DCustomEmoji),
                count - 1,
                count
            )
        }
    }
}
