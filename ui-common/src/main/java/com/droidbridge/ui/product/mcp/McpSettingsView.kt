package com.droidbridge.ui.product.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

/** The MCP revision both agent connections speak; About shows it. Local MCP also serves the 2025 revisions. */
const val MCP_PROTOCOL_VERSION = "2026-07-28"

/** The tool permission groups a token can grant, in display order. */
val MCP_TOKEN_PERMISSIONS = listOf(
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
 * The prompt a user hands an AI agent so it connects itself to Local MCP. The localized template
 * takes the endpoint (%1$s), its port for `adb forward` (%2$s) and the bearer token (%3$s).
 */
object McpSetupPrompt {
    /** Returns null when the endpoint names no usable port. */
    fun compose(template: String, endpoint: String, token: String): String? {
        val port = runCatching { java.net.URI(endpoint).port }.getOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (token.isEmpty()) return null
        return String.format(java.util.Locale.ROOT, template, endpoint, port.toString(), token)
    }
}

enum class McpListenerState { Stopped, Running, Failed }

/** One validated S-MCP-003 settings reply; tokens are never part of it. */
data class McpSettingsView(
    val enabled: Boolean,
    val listener: McpListenerState,
    val reason: String?,
    val endpoint: String,
    val protocolVersion: String,
)

/** Public metadata for one MCP token; the secret is only returned by an explicit reveal. */
data class McpTokenView(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val permissions: List<String>,
)

object McpSettingsReplies {
    /** Returns null for `{error}` or any reply outside the exact S-MCP-003 shape. */
    fun settings(reply: String): McpSettingsView? = runCatching {
        val value = Json.parseToJsonElement(reply).jsonObject
        val listener = when (value.string("listener")) {
            "stopped" -> McpListenerState.Stopped
            "running" -> McpListenerState.Running
            "failed" -> McpListenerState.Failed
            else -> error("listener")
        }
        val expected = setOf("schema_version", "enabled", "listener", "endpoint", "protocol_version") +
            if (listener == McpListenerState.Failed) setOf("reason") else emptySet()
        require(value.keys == expected && value.version())
        McpSettingsView(
            enabled = requireNotNull((value.getValue("enabled") as JsonPrimitive).takeUnless { it.isString }?.booleanOrNull),
            listener = listener,
            reason = if (listener == McpListenerState.Failed) value.string("reason") else null,
            endpoint = value.string("endpoint"),
            protocolVersion = value.string("protocol_version"),
        )
    }.getOrNull()

    /** Returns the token list metadata, or null for `{error}` or a malformed reply. */
    fun tokens(reply: String): List<McpTokenView>? = runCatching {
        val value = Json.parseToJsonElement(reply).jsonObject
        require(value.keys == setOf("tokens"))
        val elements = value.getValue("tokens") as? JsonArray ?: error("tokens")
        elements.map { element -> tokenMetadata(element as? JsonObject ?: error("token")) }
    }.getOrNull()

    /** Returns the revealed token with its id, or null for `{error}` or a malformed reply. */
    fun token(reply: String): RevealedToken? = runCatching {
        val value = Json.parseToJsonElement(reply).jsonObject
        require(value.keys == setOf("id", "token"))
        RevealedToken(
            id = value.string("id"),
            token = value.string("token").takeIf(String::isNotEmpty) ?: error("token"),
        )
    }.getOrNull()

    /** Parses a create/update metadata reply; null for `{error}` or a malformed reply. */
    fun tokenMetadata(reply: String): McpTokenView? = runCatching {
        tokenMetadata(Json.parseToJsonElement(reply).jsonObject)
    }.getOrNull()

    private fun tokenMetadata(value: JsonObject): McpTokenView {
        require(value.keys == setOf("id", "name", "enabled", "permissions"))
        val permissions = value.getValue("permissions").array().map { element ->
            val primitive = element as? JsonPrimitive ?: error("permission")
            require(primitive.isString)
            primitive.content
        }
        require(permissions.all { it in MCP_TOKEN_PERMISSIONS })
        return McpTokenView(
            id = value.string("id"),
            name = value.string("name"),
            enabled = requireNotNull((value.getValue("enabled") as JsonPrimitive).takeUnless { it.isString }?.booleanOrNull),
            permissions = permissions,
        )
    }

    private fun JsonObject.version(): Boolean =
        (get("schema_version") as? JsonPrimitive)?.let { !it.isString && it.content == "1" } == true

    private fun JsonObject.string(name: String): String =
        (getValue(name) as JsonPrimitive).also { require(it.isString) }.content

    private fun kotlinx.serialization.json.JsonElement.array(): JsonArray =
        this as? JsonArray ?: error("array")
}

data class RevealedToken(val id: String, val token: String)
