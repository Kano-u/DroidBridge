package com.droidbridge.standalone.runtimehost

import com.droidbridge.ui.product.mcp.MCP_PROTOCOL_VERSION
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The native loopback listener as the settings controller drives it. */
internal interface McpListenerPort {
    fun start(port: Int, tokens: String): Boolean
    fun setTokens(tokens: String): Boolean
    fun stop(): Boolean

    /** `stopped`, `running`, or `failed` once serving ended by itself. */
    fun state(): String
}

internal class NativeMcpListener(private val productVersion: String) : McpListenerPort {
    override fun start(port: Int, tokens: String): Boolean =
        NativeRuntime.nativeMcpStart(port, tokens, productVersion)

    override fun setTokens(tokens: String): Boolean = NativeRuntime.nativeMcpSetTokens(tokens)

    override fun stop(): Boolean = NativeRuntime.nativeMcpStop()

    override fun state(): String = NativeRuntime.nativeMcpState() ?: LISTENER_FAILED
}

/** The mode and durability operations the settings file needs from the platform. */
internal interface McpSettingsFileSystem {
    fun restrictToOwner(file: File)
    fun isOwnerOnly(file: File): Boolean
    fun syncDirectory(directory: File)
}

internal class AndroidMcpSettingsFileSystem : McpSettingsFileSystem {
    override fun restrictToOwner(file: File) {
        Os.chmod(file.absolutePath, OWNER_ONLY_MODE)
    }

    override fun isOwnerOnly(file: File): Boolean =
        Os.stat(file.absolutePath).st_mode and PERMISSION_BITS == OWNER_ONLY_MODE

    override fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

    private companion object {
        const val OWNER_ONLY_MODE = 0b110_000_000
        const val PERMISSION_BITS = 0b111_111_111
    }
}

internal data class McpToken(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val permissions: Set<String>,
    val token: String,
)

internal val MCP_PERMISSIONS = listOf(
    "context",
    "filesystem",
    "command",
    "network",
    "visual",
    "android",
    "automation",
    "task_control",
)

/**
 * The only writer and in-memory authority of `mcp.json` (S-MCP-003). Every mutation holds one
 * lock and commits the file before the in-memory snapshot, the listener token directory or the UI
 * reply changes; enable and disable follow the S-MCP-004 foreground/listener order.
 */
internal class McpSettingsController(
    directory: File,
    private val listener: McpListenerPort,
    private val port: Int,
    private val fileSystem: McpSettingsFileSystem,
    private val random: SecureRandom = SecureRandom(),
) {
    private val file = File(directory, FILE_NAME)
    private val lock = Any()
    private var committed: Committed? = null
    private var listenerFailure: String? = null

    private data class Committed(val enabled: Boolean, val tokens: List<McpToken>)

    val endpoint = "http://127.0.0.1:$port/mcp"

    /** Told the committed enabled value when it is set and after every commit. */
    var enabledObserver: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            value?.invoke(synchronized(lock) { load().getOrNull()?.enabled == true })
        }

    fun settings(): String = synchronized(lock) {
        load().fold(::status) { IO_ERROR }
    }

    fun setEnabled(enabled: Boolean, foreground: (Boolean) -> Unit): String = synchronized(lock) {
        val current = load().getOrElse { return IO_ERROR }
        if (enabled) {
            val next = if (current.enabled) current else commit(current.copy(enabled = true)).getOrElse { return IO_ERROR }
            startListener(next, foreground)
            status(next)
        } else {
            if (!listener.stop()) return IO_ERROR
            listenerFailure = null
            foreground(false)
            val next = if (!current.enabled) current else commit(current.copy(enabled = false)).getOrElse { return IO_ERROR }
            status(next)
        }
    }

    fun tokens(): String = synchronized(lock) {
        load().fold(
            { settings ->
                buildJsonObject {
                    put(
                        "tokens",
                        buildJsonArray { settings.tokens.forEach { add(metadata(it)) } },
                    )
                }.toString()
            },
            { error("IO_ERROR") },
        )
    }

    fun create(name: String, permissions: List<String>): String = synchronized(lock) {
        if (!validName(name) || !validPermissions(permissions)) return error("INVALID_CONFIG")
        val current = load().getOrElse { return error("IO_ERROR") }
        if (current.tokens.size >= MAX_TOKENS) return error("TOKEN_LIMIT")
        val entry = McpToken(
            id = UUID.randomUUID().toString(),
            name = name,
            enabled = true,
            permissions = permissions.toSet(),
            token = newToken(),
        )
        val next = commit(current.copy(tokens = current.tokens + entry)).getOrElse { return error("IO_ERROR") }
        syncListenerTokens(next)
        metadata(entry).toString()
    }

    fun update(id: String, name: String, permissions: List<String>, enabled: Boolean): String = synchronized(lock) {
        if (!validName(name) || !validPermissions(permissions)) return error("INVALID_CONFIG")
        val current = load().getOrElse { return error("IO_ERROR") }
        val index = current.tokens.indexOfFirst { it.id == id }
        if (index < 0) return error("TOKEN_NOT_FOUND")
        val entry = current.tokens[index].copy(
            name = name,
            enabled = enabled,
            permissions = permissions.toSet(),
        )
        val tokens = current.tokens.toMutableList().also { it[index] = entry }
        val next = commit(current.copy(tokens = tokens)).getOrElse { return error("IO_ERROR") }
        syncListenerTokens(next)
        metadata(entry).toString()
    }

    fun delete(id: String): String = synchronized(lock) {
        val current = load().getOrElse { return error("IO_ERROR") }
        if (current.tokens.none { it.id == id }) return error("TOKEN_NOT_FOUND")
        val next = commit(current.copy(tokens = current.tokens.filterNot { it.id == id }))
            .getOrElse { return error("IO_ERROR") }
        syncListenerTokens(next)
        buildJsonObject { put("deleted", id) }.toString()
    }

    fun rotate(id: String): String = synchronized(lock) {
        val current = load().getOrElse { return error("IO_ERROR") }
        val index = current.tokens.indexOfFirst { it.id == id }
        if (index < 0) return error("TOKEN_NOT_FOUND")
        val secret = newToken()
        val entry = current.tokens[index].copy(token = secret)
        val tokens = current.tokens.toMutableList().also { it[index] = entry }
        val next = commit(current.copy(tokens = tokens)).getOrElse { return error("IO_ERROR") }
        syncListenerTokens(next)
        buildJsonObject {
            put("id", id)
            put("token", secret)
        }.toString()
    }

    fun reveal(id: String): String = synchronized(lock) {
        load().fold(
            { settings ->
                val entry = settings.tokens.firstOrNull { it.id == id } ?: return@fold error("TOKEN_NOT_FOUND")
                buildJsonObject {
                    put("id", entry.id)
                    put("token", entry.token)
                }.toString()
            },
            { error("IO_ERROR") },
        )
    }
    /** Stops the listener with its Service, leaving the committed preference for the next UI bind. */
    fun suspendListener() = synchronized(lock) {
        listener.stop()
    }

    /** Restarts a stopped or failed listener while MCP is enabled, for a UI client bind. */
    fun restore(foreground: (Boolean) -> Unit): Unit = synchronized(lock) {
        val current = load().getOrNull() ?: return
        if (current.enabled) startListener(current, foreground)
    }

    private fun startListener(settings: Committed, foreground: (Boolean) -> Unit) {
        if (listener.state() == LISTENER_RUNNING) {
            listenerFailure = null
            return
        }
        try {
            foreground(true)
        } catch (_: RuntimeException) {
            listenerFailure = FGS_START_REJECTED
            return
        }
        if (listener.start(port, encodeTokens(settings.tokens))) {
            listenerFailure = null
        } else {
            listenerFailure = MCP_LISTENER_FAILED
            foreground(false)
        }
    }

    private fun status(settings: Committed): String {
        val observed = listener.state()
        val reason = listenerFailure ?: MCP_LISTENER_FAILED.takeIf { observed == LISTENER_FAILED }
        val state = when {
            settings.enabled && reason != null -> LISTENER_FAILED
            observed == LISTENER_RUNNING -> LISTENER_RUNNING
            else -> LISTENER_STOPPED
        }
        return buildJsonObject {
            put("schema_version", REPLY_SCHEMA_VERSION)
            put("enabled", settings.enabled)
            put("listener", state)
            if (state == LISTENER_FAILED) put("reason", reason)
            put("endpoint", endpoint)
            put("protocol_version", MCP_PROTOCOL_VERSION)
        }.toString()
    }

    private fun load(): Result<Committed> {
        committed?.let { return Result.success(it) }
        if (!file.exists()) return commit(Committed(enabled = false, tokens = listOf(defaultToken())))
        return runCatching {
            check(fileSystem.isOwnerOnly(file))
            val text = file.readText()
            decode(text) ?: commit(Committed(enabled = legacyEnabled(text), tokens = listOf(defaultToken()))).getOrThrow()
        }.onSuccess { committed = it }
    }

    private fun commit(next: Committed): Result<Committed> = runCatching {
        val directory = checkNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdirs())
        val temporary = File(directory, "$FILE_NAME.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                fileSystem.restrictToOwner(temporary)
                output.write(encode(next).encodeToByteArray())
                output.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            fileSystem.syncDirectory(directory)
            check(fileSystem.isOwnerOnly(file))
        } finally {
            if (temporary.exists()) check(temporary.delete())
        }
        committed = next
        enabledObserver?.invoke(next.enabled)
        next
    }.onFailure {
        // The file is authoritative again on the next read; the snapshot never runs ahead of it.
        committed = null
    }

    private fun syncListenerTokens(settings: Committed) {
        if (!listener.setTokens(encodeTokens(settings.tokens))) {
            listener.stop()
            if (settings.enabled) listenerFailure = MCP_LISTENER_FAILED
        }
    }

    private fun metadata(token: McpToken) = buildJsonObject {
        put("id", token.id)
        put("name", token.name)
        put("enabled", token.enabled)
        put("permissions", buildJsonArray { token.permissions.forEach { add(JsonPrimitive(it)) } })
    }

    private fun error(code: String) = buildJsonObject {
        put("schema_version", REPLY_SCHEMA_VERSION)
        put("error", code)
    }.toString()

    private fun validName(name: String): Boolean =
        name == name.trim() && name.isNotEmpty() && name.length <= NAME_MAX

    private fun validPermissions(permissions: List<String>): Boolean =
        permissions.distinct().size == permissions.size && permissions.all { it in MCP_PERMISSIONS }

    private fun defaultToken(): McpToken = McpToken(
        id = UUID.randomUUID().toString(),
        name = "Default",
        enabled = true,
        permissions = MCP_PERMISSIONS.toSet(),
        token = newToken(),
    )

    private fun newToken(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(TOKEN_BYTES).also(random::nextBytes))

    private fun encodeTokens(tokens: List<McpToken>): String =
        buildJsonArray {
            tokens.forEach { token ->
                add(
                    buildJsonObject {
                        put("id", token.id)
                        put("name", token.name)
                        put("enabled", token.enabled)
                        put("permissions", buildJsonArray { token.permissions.forEach { add(JsonPrimitive(it)) } })
                        put("token", token.token)
                    },
                )
            }
        }.toString()

    private companion object {
        const val FILE_NAME = "mcp.json"
        const val FILE_SCHEMA_VERSION = 2
        const val REPLY_SCHEMA_VERSION = 1
        const val TOKEN_BYTES = 32
        const val MAX_TOKENS = 32
        const val NAME_MAX = 64
        const val MCP_LISTENER_FAILED = "MCP_LISTENER_FAILED"
        const val FGS_START_REJECTED = "FGS_START_REJECTED"
        const val IO_ERROR = """{"schema_version":1,"error":"IO_ERROR"}"""
        private val TOKEN = Regex("[A-Za-z0-9_-]{43}")
        private val UUID_V4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

        fun encode(settings: Committed): String = buildJsonObject {
            put("schema_version", FILE_SCHEMA_VERSION)
            put("enabled", settings.enabled)
            put(
                "tokens",
                buildJsonArray {
                    settings.tokens.forEach { token ->
                        add(
                            buildJsonObject {
                                put("id", token.id)
                                put("name", token.name)
                                put("enabled", token.enabled)
                                put("permissions", buildJsonArray { token.permissions.forEach { add(JsonPrimitive(it)) } })
                                put("token", token.token)
                            },
                        )
                    }
                },
            )
        }.toString()

        fun decode(text: String): Committed? {
            return runCatching {
                val value = Json.parseToJsonElement(text).jsonObject
                require(value.keys == setOf("schema_version", "enabled", "tokens"))
                val version = value.getValue("schema_version").jsonPrimitive
                require(!version.isString && version.content == FILE_SCHEMA_VERSION.toString())
                val enabled = value.getValue("enabled").jsonPrimitive
                require(!enabled.isString)
                val tokens = value.getValue("tokens").jsonArray.map { parseToken(it.jsonObject) }
                require(tokens.size <= MAX_TOKENS)
                require(tokens.map { it.id }.distinct().size == tokens.size)
                require(tokens.map { it.token }.distinct().size == tokens.size)
                Committed(requireNotNull(enabled.booleanOrNull), tokens)
            }.getOrNull()
        }

        fun parseToken(value: kotlinx.serialization.json.JsonObject): McpToken {
            require(value.keys == setOf("id", "name", "enabled", "permissions", "token"))
            val id = value.getValue("id") as JsonPrimitive
            require(id.isString && UUID_V4.matches(id.content))
            val name = value.getValue("name") as JsonPrimitive
            require(name.isString && name.content.isNotEmpty() && name.content.length <= NAME_MAX && name.content.trim() == name.content)
            val enabled = value.getValue("enabled").jsonPrimitive
            require(!enabled.isString)
            val token = value.getValue("token") as JsonPrimitive
            require(token.isString && isToken(token.content))
            val permissions = value.getValue("permissions").jsonArray.map {
                val permission = it.jsonPrimitive
                require(permission.isString && permission.content in MCP_PERMISSIONS)
                permission.content
            }
            require(permissions.distinct().size == permissions.size)
            return McpToken(
                id = id.content,
                name = name.content,
                enabled = requireNotNull(enabled.booleanOrNull),
                permissions = permissions.toSet(),
                token = token.content,
            )
        }

        fun legacyEnabled(text: String): Boolean =
            runCatching {
                val value = Json.parseToJsonElement(text).jsonObject
                val enabled = value.getValue("enabled").jsonPrimitive
                !enabled.isString && enabled.booleanOrNull == true
            }.getOrDefault(false)

        fun isToken(value: String): Boolean =
            TOKEN.matches(value) && Base64.getUrlDecoder().decode(value).size == TOKEN_BYTES
    }
}

internal const val LISTENER_RUNNING = "running"
internal const val LISTENER_STOPPED = "stopped"
internal const val LISTENER_FAILED = "failed"
