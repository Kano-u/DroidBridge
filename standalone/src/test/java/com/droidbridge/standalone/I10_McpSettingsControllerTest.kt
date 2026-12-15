package com.droidbridge.standalone

import com.droidbridge.ui.product.mcp.McpListenerState
import com.droidbridge.ui.product.mcp.McpSettingsReplies
import com.droidbridge.standalone.runtimehost.McpListenerPort
import com.droidbridge.standalone.runtimehost.McpSettingsController
import com.droidbridge.standalone.runtimehost.McpSettingsFileSystem
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class I10_McpSettingsControllerTest {
    private val directory: File = Files.createTempDirectory("droidbridge-i10-mcp").toFile()
    private val listener = FakeListener()
    private val fileSystem = FakeFileSystem()
    private val foreground = mutableListOf<Boolean>()

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun controller() = McpSettingsController(directory, listener, DEBUG_PORT, fileSystem)

    private fun file(): JsonObject {
        val value = Json.parseToJsonElement(File(directory, "mcp.json").readText()).jsonObject
        assertEquals(setOf("schema_version", "enabled", "tokens"), value.keys)
        assertEquals("2", value.getValue("schema_version").jsonPrimitive.content)
        return value
    }

    private fun fileTokens(): List<JsonObject> =
        (file().getValue("tokens") as JsonArray).map { it.jsonObject }

    private fun listenerTokens(): List<JsonObject> =
        (Json.parseToJsonElement(requireNotNull(listener.tokens)) as JsonArray).map { it.jsonObject }

    @Test
    fun I10_G06_missingFileIsCreatedDisabledWithAFreshDefaultToken() {
        val reply = requireNotNull(McpSettingsReplies.settings(controller().settings()))
        assertFalse(reply.enabled)
        assertEquals(McpListenerState.Stopped, reply.listener)
        assertEquals("http://127.0.0.1:18765/mcp", reply.endpoint)
        assertEquals("2026-07-28", reply.protocolVersion)

        val token = fileTokens().single()
        assertEquals("Default", token.getValue("name").jsonPrimitive.content)
        assertEquals("true", token.getValue("enabled").jsonPrimitive.content)
        val secret = token.getValue("token").jsonPrimitive.content
        assertEquals(32, Base64.getUrlDecoder().decode(secret).size)
        assertFalse(secret.contains('='))
        val listed = requireNotNull(McpSettingsReplies.tokens(controller().tokens())).single()
        assertEquals("Default", listed.name)
        assertEquals(8, listed.permissions.size)
        assertFalse(controller().settings().contains(secret))
        assertTrue(fileSystem.restricted.isNotEmpty())
        assertFalse(File(directory, "mcp.json.tmp").exists())
    }

    @Test
    fun I10_G06_enableCommitsThenTakesForegroundThenBindsCommittedTokens() {
        val controller = controller()
        val reply = requireNotNull(McpSettingsReplies.settings(controller.setEnabled(true, foreground::add)))
        assertTrue(reply.enabled)
        assertEquals(McpListenerState.Running, reply.listener)
        assertEquals(listOf(true), foreground)
        assertEquals("true", file().getValue("enabled").jsonPrimitive.content)
        assertEquals(fileTokens(), listenerTokens())
        assertEquals(listOf("commit", "foreground", "start"), fileSystem.events.take(1) + listener.events)

        val disabled = requireNotNull(McpSettingsReplies.settings(controller.setEnabled(false, foreground::add)))
        assertFalse(disabled.enabled)
        assertEquals(McpListenerState.Stopped, disabled.listener)
        assertEquals(listOf(true, false), foreground)
        assertEquals("false", file().getValue("enabled").jsonPrimitive.content)
    }

    @Test
    fun I10_G06_listenerAndForegroundFailuresKeepEnabledCommittedWithReasons() {
        val rejecting = McpSettingsController(directory, listener, DEBUG_PORT, fileSystem)
        val rejected = requireNotNull(
            McpSettingsReplies.settings(rejecting.setEnabled(true) { throw IllegalStateException("background") }),
        )
        assertEquals(McpListenerState.Failed, rejected.listener)
        assertEquals("FGS_START_REJECTED", rejected.reason)
        assertEquals("true", file().getValue("enabled").jsonPrimitive.content)
        assertNull(listener.tokens)

        listener.bindable = false
        val failed = requireNotNull(McpSettingsReplies.settings(controller().setEnabled(true, foreground::add)))
        assertEquals(McpListenerState.Failed, failed.listener)
        assertEquals("MCP_LISTENER_FAILED", failed.reason)
        assertEquals(listOf(true, false), foreground)
    }

    @Test
    fun I10_G06_tokenLifecycleCommitsBeforeUpdatingListener() {
        val controller = controller()
        controller.setEnabled(true, foreground::add)
        val first = fileTokens().single()
        val firstId = first.getValue("id").jsonPrimitive.content
        val oldSecret = first.getValue("token").jsonPrimitive.content

        val created = requireNotNull(McpSettingsReplies.tokenMetadata(
            controller.create("Second", listOf("context", "filesystem")),
        ))
        assertEquals("Second", created.name)
        assertEquals(listOf("context", "filesystem"), created.permissions)
        assertEquals(2, fileTokens().size)
        assertEquals(fileTokens(), listenerTokens())
        val secondId = created.id
        val secondSecret = requireNotNull(McpSettingsReplies.token(controller.reveal(secondId))).token

        val updated = requireNotNull(McpSettingsReplies.tokenMetadata(
            controller.update(secondId, "Renamed", listOf("network"), false),
        ))
        assertEquals("Renamed", updated.name)
        assertFalse(updated.enabled)
        assertEquals(listOf("network"), updated.permissions)
        assertEquals(fileTokens(), listenerTokens())
        assertEquals(secondSecret, listenerTokens().first { it.getValue("id").jsonPrimitive.content == secondId }
            .getValue("token").jsonPrimitive.content)

        val rotated = requireNotNull(McpSettingsReplies.token(controller.rotate(secondId)))
        assertEquals(secondId, rotated.id)
        assertNotEquals(secondSecret, rotated.token)
        assertEquals(rotated.token, listenerTokens().first { it.getValue("id").jsonPrimitive.content == secondId }
            .getValue("token").jsonPrimitive.content)
        assertEquals(oldSecret, fileTokens().first { it.getValue("id").jsonPrimitive.content == firstId }
            .getValue("token").jsonPrimitive.content)

        val beforeFailure = File(directory, "mcp.json").readText()
        val listenerBeforeFailure = listener.tokens
        fileSystem.failRestrict = true
        assertEquals(IO_ERROR, controller.create("Third", listOf("context")))
        assertEquals(IO_ERROR, controller.update(firstId, "Changed", listOf("context"), true))
        assertEquals(IO_ERROR, controller.delete(firstId))
        assertEquals(IO_ERROR, controller.rotate(firstId))
        fileSystem.failRestrict = false
        assertEquals(beforeFailure, File(directory, "mcp.json").readText())
        assertEquals(listenerBeforeFailure, listener.tokens)

        assertEquals(secondId, controller.delete(secondId)
            .let { Json.parseToJsonElement(it).jsonObject.getValue("deleted").jsonPrimitive.content })
        assertEquals(1, fileTokens().size)
        assertEquals(fileTokens(), listenerTokens())
        assertEquals("{\"schema_version\":1,\"error\":\"TOKEN_NOT_FOUND\"}", controller.reveal(secondId))
        assertEquals("TOKEN_NOT_FOUND", Json.parseToJsonElement(controller.rotate(secondId)).jsonObject
            .getValue("error").jsonPrimitive.content)
    }

    @Test
    fun I10_G06_malformedOrLegacySettingsResetToDefaultWithoutStartingListener() {
        val legacy = "{\"schema_version\":1,\"enabled\":true,\"token\":\"$VALID_TOKEN\"}"
        File(directory, "mcp.json").writeText(legacy)
        val controller = controller()
        val reply = requireNotNull(McpSettingsReplies.settings(controller.settings()))
        assertTrue(reply.enabled)
        assertEquals(McpListenerState.Stopped, reply.listener)
        assertEquals(1, fileTokens().size)
        assertEquals("Default", fileTokens().single().getValue("name").jsonPrimitive.content)
        assertTrue(listener.events.isEmpty())
        assertTrue(foreground.isEmpty())

        for (content in listOf(
            "{\"schema_version\":2,\"enabled\":true}",
            "{\"schema_version\":2,\"enabled\":\"true\",\"tokens\":[]}",
            "not json",
        )) {
            File(directory, "mcp.json").writeText(content)
            val malformed = McpSettingsController(directory, listener, DEBUG_PORT, fileSystem)
            val reset = requireNotNull(McpSettingsReplies.settings(malformed.settings()))
            assertEquals(McpListenerState.Stopped, reset.listener)
            assertEquals(1, fileTokens().size)
            assertTrue(listener.events.isEmpty())
        }

        fileSystem.ownerOnly = false
        val exposed = McpSettingsController(directory, listener, DEBUG_PORT, fileSystem)
        assertEquals(IO_ERROR, exposed.settings())
        assertEquals(IO_ERROR, exposed.tokens())
        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun I10_G06_restoreStartsOnlyAnEnabledStoppedListener() {
        val disabled = controller()
        disabled.setEnabled(false, foreground::add)
        listener.events.clear()
        foreground.clear()
        disabled.suspendListener()
        disabled.restore(foreground::add)
        assertTrue(listener.events.isEmpty())

        val enabled = controller()
        enabled.setEnabled(true, foreground::add)
        listener.events.clear()
        foreground.clear()
        enabled.suspendListener()
        enabled.restore(foreground::add)
        assertEquals(listOf("foreground", "start"), listener.events)
        assertEquals(fileTokens(), listenerTokens())
        enabled.restore(foreground::add)
        assertEquals(listOf("foreground", "start"), listener.events)

        enabled.suspendListener()
        assertEquals(McpListenerState.Stopped, McpSettingsReplies.settings(enabled.settings())?.listener)
        assertEquals("true", file().getValue("enabled").jsonPrimitive.content)
    }

    private inner class FakeListener : McpListenerPort {
        var tokens: String? = null
        var bindable = true
        private var running = false
        val events = mutableListOf<String>()

        override fun start(port: Int, tokens: String): Boolean {
            assertEquals(DEBUG_PORT, port)
            events += "foreground".takeIf { foreground.lastOrNull() == true } ?: "start-without-foreground"
            events += "start"
            if (!bindable) return false
            this.tokens = tokens
            running = true
            return true
        }

        override fun setTokens(tokens: String): Boolean {
            if (running) this.tokens = tokens
            return true
        }

        override fun stop(): Boolean {
            running = false
            tokens = null
            return true
        }

        override fun state(): String = if (running) "running" else "stopped"
    }

    private class FakeFileSystem : McpSettingsFileSystem {
        val restricted = mutableListOf<File>()
        val events = mutableListOf<String>()
        var failRestrict = false
        var ownerOnly = true

        override fun restrictToOwner(file: File) {
            if (failRestrict) throw java.io.IOException("chmod failed")
            restricted += file
        }

        override fun isOwnerOnly(file: File): Boolean = ownerOnly

        override fun syncDirectory(directory: File) {
            events += "commit"
        }
    }

    private companion object {
        const val DEBUG_PORT = 18765
        const val IO_ERROR = "{\"schema_version\":1,\"error\":\"IO_ERROR\"}"
        const val VALID_TOKEN = "tXw1sO3n6b2WqQm9J0gKf8yVhZcR4dLpA7eNuTiYkMs"
    }
}
