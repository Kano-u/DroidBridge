package com.droidbridge.ui.mcp

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.PersistableBundle
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.droidbridge.ui.R
import com.droidbridge.ui.client.ClientState
import com.droidbridge.ui.client.RuntimeConnection
import com.droidbridge.ui.common.RowIcon
import com.droidbridge.ui.product.home.HomeProjection
import com.droidbridge.ui.product.mcp.MCP_TOKEN_PERMISSIONS
import com.droidbridge.ui.product.mcp.McpListenerState
import com.droidbridge.ui.product.mcp.McpSettingsReplies
import com.droidbridge.ui.product.mcp.McpSettingsView
import com.droidbridge.ui.product.mcp.McpSetupPrompt
import com.droidbridge.ui.product.mcp.McpTokenView
import com.droidbridge.ui.product.mcp.TunnelRuntimeState
import com.droidbridge.ui.product.mcp.TunnelSettingsReplies
import com.droidbridge.ui.product.mcp.TunnelSettingsView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class McpUiState(
    val settings: McpSettingsView? = null,
    val tokens: List<McpTokenView> = emptyList(),
    val tunnelSettings: TunnelSettingsView? = null,
    /** A tunnel read that failed is not the same fact as a tunnel that is not configured. */
    val tunnelFailed: Boolean = false,
    val loading: Boolean = true,
    val failed: Boolean = false,
    /** Revealed secrets by token id; dropped with this route's ViewModel. */
    val revealedTokens: Map<String, String> = emptyMap(),
)

class McpViewModel(private val client: RuntimeConnection) : ViewModel() {
    private val mutableState = MutableStateFlow(McpUiState())
    val state: StateFlow<McpUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            client.state.collect { connection ->
                if (connection is ClientState.Available && mutableState.value.settings == null) refresh()
            }
        }
    }

    fun refresh() {
        mutableState.update { it.copy(loading = true) }
        viewModelScope.launch { reload(clearRevealedFor = null) }
    }

    private suspend fun reload(clearRevealedFor: String?) {
        val settings = runCatching { client.mcpSettings() }.getOrNull()?.let(McpSettingsReplies::settings)
        val tokens = runCatching { client.mcpTokens() }.getOrNull()?.let(McpSettingsReplies::tokens)
        val tunnelSettings = runCatching { client.tunnelSettings() }.getOrNull()?.let(TunnelSettingsReplies::settings)
        mutableState.update { current ->
            current.copy(
                settings = settings ?: current.settings,
                tokens = tokens ?: current.tokens,
                tunnelSettings = tunnelSettings ?: current.tunnelSettings,
                tunnelFailed = tunnelSettings == null,
                loading = false,
                failed = settings == null || tokens == null,
                revealedTokens = if (clearRevealedFor == null) current.revealedTokens
                else current.revealedTokens - clearRevealedFor,
            )
        }
    }

    fun setEnabled(enabled: Boolean) = mutate {
        client.setMcpEnabled(enabled).let(McpSettingsReplies::settings) != null
    }

    /** A notification decision changes a grant the Runtime reports, so it is read again. */
    fun notificationsDecided() = client.recheck()

    fun createToken(name: String, permissions: Set<String>) = mutate {
        client.createMcpToken(name, permissions).let(McpSettingsReplies::tokenMetadata) != null
    }

    fun updateToken(id: String, name: String, permissions: Set<String>, enabled: Boolean) = mutate {
        client.updateMcpToken(id, name, permissions, enabled).let(McpSettingsReplies::tokenMetadata) != null
    }

    fun deleteToken(id: String) = mutate(clearRevealedFor = id) {
        runCatching { client.deleteMcpToken(id) }.isSuccess
    }

    fun rotateToken(id: String) = mutate(clearRevealedFor = id) {
        client.rotateMcpToken(id).let(McpSettingsReplies::token) != null
    }

    fun revealToken(id: String) {
        viewModelScope.launch {
            val token = runCatching { client.revealMcpToken(id) }.getOrNull()
                ?.let(McpSettingsReplies::token)
                ?.takeIf { it.id == id }
            mutableState.update {
                if (token == null) it.copy(failed = true)
                else it.copy(revealedTokens = it.revealedTokens + (id to token.token))
            }
        }
    }

    /** Reads one token for a Copy action without revealing it on screen. */
    suspend fun tokenForCopy(id: String): String? {
        mutableState.value.revealedTokens[id]?.let { return it }
        return runCatching { client.revealMcpToken(id) }.getOrNull()
            ?.let(McpSettingsReplies::token)
            ?.takeIf { it.id == id }
            ?.token
    }

    fun copyFailed() = mutableState.update { it.copy(failed = true) }

    private fun mutate(clearRevealedFor: String? = null, call: suspend () -> Boolean) {
        mutableState.update { it.copy(loading = true) }
        viewModelScope.launch {
            if (runCatching { call() }.getOrDefault(false)) {
                reload(clearRevealedFor)
            } else {
                mutableState.update { it.copy(loading = false, failed = true) }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun McpRoute(
    viewModel: McpViewModel,
    notificationsUnavailable: Boolean,
    shouldRequestNotifications: () -> Boolean,
    finishSetup: (() -> Unit)?,
    back: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    var confirmRotate by remember { mutableStateOf<McpTokenView?>(null) }
    var confirmDelete by remember { mutableStateOf<McpTokenView?>(null) }
    var editing by remember { mutableStateOf<McpTokenView?>(null) }
    var creating by remember { mutableStateOf(false) }
    val copiedText = stringResource(R.string.snackbar_token_copied)
    val promptCopiedText = stringResource(R.string.snackbar_setup_prompt_copied)
    val promptTemplate = stringResource(R.string.mcp_setup_prompt_template)
    // Denial still commits enable; the warning row then explains the limited visibility.
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.notificationsDecided()
        viewModel.setEnabled(true)
    }
    Scaffold(
        modifier = Modifier.testTag("route:MCP"),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.home_mcp)) },
                navigationIcon = {
                    IconButton(onClick = back, modifier = Modifier.testTag("route:MCP:back")) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.home_mcp))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
        bottomBar = {
            finishSetup?.let { finish ->
                Button(
                    onClick = finish,
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).heightIn(min = 56.dp)
                        .testTag("mcp:finish_setup"),
                ) { Text(stringResource(R.string.action_finish_setup)) }
            }
        },
    ) { padding ->
        val settings = state.settings
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (state.failed || settings == null) {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(if (state.failed) R.string.state_error else R.string.state_loading)) },
                        trailingContent = if (state.failed) ({
                            Button(onClick = viewModel::refresh, modifier = Modifier.testTag("mcp:retry")) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }) else null,
                        modifier = Modifier.testTag("mcp:state"),
                    )
                }
            }
            if (settings != null) {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.mcp_enable)) },
                        leadingContent = { RowIcon(R.drawable.ic_power) },
                        trailingContent = {
                            Switch(
                                checked = settings.enabled,
                                enabled = !state.loading,
                                onCheckedChange = { enabled ->
                                    if (enabled && shouldRequestNotifications()) {
                                        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        viewModel.setEnabled(enabled)
                                    }
                                },
                                modifier = Modifier.testTag("mcp:enable"),
                            )
                        },
                    )
                }
                if (settings.enabled && notificationsUnavailable) {
                    item {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.warning_notification_visibility_limited)) },
                            leadingContent = { RowIcon(R.drawable.ic_notifications_off) },
                            trailingContent = {
                                TextButton(onClick = {
                                    context.startActivity(
                                        Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                                            .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName),
                                    )
                                }) { Text(stringResource(R.string.action_open_settings)) }
                            },
                            modifier = Modifier.testTag("mcp:notification_warning"),
                        )
                    }
                }
                item {
                    val failedReason = listenerReason(settings)
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.mcp_runtime_state)) },
                        leadingContent = { RowIcon(R.drawable.ic_monitor_heart) },
                        supportingContent = {
                            Text(stringResource(mcpStateLabel(HomeProjection.mcpRow(settings))))
                            if (settings.enabled && settings.listener != McpListenerState.Running) {
                                Text(stringResource(failedReason ?: R.string.state_error))
                            }
                        },
                        trailingContent = if (settings.enabled && settings.listener == McpListenerState.Failed) ({
                            Button(onClick = { viewModel.setEnabled(true) }, modifier = Modifier.testTag("mcp:listener_retry")) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }) else null,
                        modifier = Modifier.testTag("mcp:runtime_state"),
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.mcp_endpoint)) },
                        leadingContent = { RowIcon(R.drawable.ic_link) },
                        supportingContent = { Text(settings.endpoint) },
                        modifier = Modifier.testTag("mcp:endpoint"),
                    )
                }
                item {
                    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            stringResource(R.string.mcp_tokens),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { creating = true },
                            enabled = state.tokens.size < 32,
                            modifier = Modifier.testTag("mcp:token_add"),
                        ) { Text(stringResource(R.string.mcp_token_add)) }
                    }
                }
                items(state.tokens, key = { it.id }) { token ->
                    val index = state.tokens.indexOf(token)
                    TokenCard(
                        token = token,
                        primary = index == 0,
                        revealed = state.revealedTokens[token.id],
                        listenerRunning = settings.enabled && settings.listener == McpListenerState.Running,
                        busy = state.loading,
                        onToggle = { enabled ->
                            viewModel.updateToken(token.id, token.name, token.permissions.toSet(), enabled)
                        },
                        onReveal = { viewModel.revealToken(token.id) },
                        onCopy = {
                            scope.launch {
                                val secret = viewModel.tokenForCopy(token.id)
                                val copied = secret != null && runCatching {
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(sensitiveClip(copiedText, secret))
                                }.isSuccess
                                if (copied) snackbars.showSnackbar(copiedText) else viewModel.copyFailed()
                            }
                        },
                        onCopyPrompt = {
                            scope.launch {
                                val prompt = viewModel.tokenForCopy(token.id)?.let { secret ->
                                    McpSetupPrompt.compose(promptTemplate, settings.endpoint, secret)
                                }
                                val copied = prompt != null && runCatching {
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(sensitiveClip(promptCopiedText, prompt))
                                }.isSuccess
                                if (copied) snackbars.showSnackbar(promptCopiedText) else viewModel.copyFailed()
                            }
                        },
                        onEdit = { editing = token },
                        onRotate = { confirmRotate = token },
                        onDelete = { confirmDelete = token },
                    )
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.mcp_setup_prompt)) },
                        leadingContent = { RowIcon(R.drawable.ic_smart_toy) },
                        supportingContent = { Text(stringResource(R.string.mcp_setup_prompt_summary)) },
                    )
                }
            }
        }
    }
    confirmRotate?.let { token ->
        AlertDialog(
            onDismissRequest = { confirmRotate = null },
            title = { Text(stringResource(R.string.dialog_rotate_token_title)) },
            text = { Text(stringResource(R.string.dialog_rotate_token_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRotate = null
                        viewModel.rotateToken(token.id)
                    },
                    modifier = Modifier.testTag("mcp:rotate:confirm"),
                ) { Text(stringResource(R.string.action_regenerate)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRotate = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    confirmDelete?.let { token ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.mcp_token_delete_title)) },
            text = { Text(stringResource(R.string.mcp_token_delete_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = null
                        viewModel.deleteToken(token.id)
                    },
                    modifier = Modifier.testTag("mcp:token_delete:confirm"),
                ) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    if (creating || editing != null) {
        TokenEditorDialog(
            initial = editing,
            onDismiss = { creating = false; editing = null },
            onConfirm = { name, permissions, enabled ->
                val target = editing
                if (target == null) viewModel.createToken(name, permissions)
                else viewModel.updateToken(target.id, name, permissions, enabled)
                creating = false
                editing = null
            },
        )
    }
    LaunchedEffect(Unit) { viewModel.refresh() }
}

@Composable
private fun TokenCard(
    token: McpTokenView,
    primary: Boolean,
    revealed: String?,
    listenerRunning: Boolean,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onReveal: () -> Unit,
    onCopy: () -> Unit,
    onCopyPrompt: () -> Unit,
    onEdit: () -> Unit,
    onRotate: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().testTag("mcp:token_card:${token.id}")) {
        ListItem(
            headlineContent = { Text(token.name) },
            leadingContent = { RowIcon(R.drawable.ic_key) },
            supportingContent = {
                Text(
                    if (token.enabled) stringResource(R.string.mcp_token_enabled)
                    else stringResource(R.string.mcp_token_disabled),
                )
                val labels = mutableListOf<String>()
                for (permission in token.permissions) labels += permissionLabel(permission)
                Text(labels.joinToString(" · "))
                Text(
                    revealed ?: MASKED_TOKEN,
                    modifier = Modifier.testTag(if (primary) "mcp:token" else "mcp:token:${token.id}"),
                )
            },
            trailingContent = {
                Switch(
                    checked = token.enabled,
                    enabled = !busy,
                    onCheckedChange = onToggle,
                    modifier = Modifier.testTag(
                        if (primary) "mcp:token_enabled" else "mcp:token_enabled:${token.id}",
                    ),
                )
            },
        )
        Row(modifier = Modifier.padding(horizontal = 16.dp)) {
            TextButton(onClick = onReveal, modifier = Modifier.testTag(if (primary) "mcp:reveal" else "mcp:reveal:${token.id}")) {
                Text(stringResource(R.string.action_reveal))
            }
            TextButton(onClick = onCopy, modifier = Modifier.testTag(if (primary) "mcp:copy" else "mcp:copy:${token.id}")) {
                Text(stringResource(R.string.action_copy))
            }
            TextButton(
                enabled = listenerRunning,
                onClick = onCopyPrompt,
                modifier = Modifier.testTag(if (primary) "mcp:setup_prompt" else "mcp:setup_prompt:${token.id}"),
            ) { Text(stringResource(R.string.mcp_setup_prompt_copy)) }
        }
        Row(modifier = Modifier.padding(horizontal = 16.dp)) {
            TextButton(onClick = onEdit, modifier = Modifier.testTag(if (primary) "mcp:token_edit" else "mcp:token_edit:${token.id}")) {
                Text(stringResource(R.string.mcp_token_edit))
            }
            TextButton(onClick = onRotate, modifier = Modifier.testTag(if (primary) "mcp:rotate" else "mcp:rotate:${token.id}")) {
                Text(stringResource(R.string.action_rotate))
            }
            TextButton(onClick = onDelete, modifier = Modifier.testTag(if (primary) "mcp:token_delete" else "mcp:token_delete:${token.id}")) {
                Text(stringResource(R.string.action_delete))
            }
        }
    }
}

@Composable
private fun TokenEditorDialog(
    initial: McpTokenView?,
    onDismiss: () -> Unit,
    onConfirm: (String, Set<String>, Boolean) -> Unit,
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name ?: "") }
    var enabled by remember(initial?.id) { mutableStateOf(initial?.enabled ?: true) }
    var permissions by remember(initial?.id) { mutableStateOf(initial?.permissions?.toSet() ?: MCP_TOKEN_PERMISSIONS.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (initial == null) R.string.mcp_token_add else R.string.mcp_token_edit))
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 64) name = it },
                    label = { Text(stringResource(R.string.mcp_token_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("mcp:token_name"),
                )
                if (initial != null) {
                    Row {
                        Text(stringResource(R.string.mcp_token_enabled), modifier = Modifier.weight(1f))
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                }
                Text(
                    stringResource(R.string.mcp_token_permissions),
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
                MCP_TOKEN_PERMISSIONS.forEach { permission ->
                    val checked = permission in permissions
                    Row {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { value ->
                                permissions = if (value) permissions + permission else permissions - permission
                            },
                            modifier = Modifier.testTag("mcp:permission:$permission"),
                        )
                        Column(modifier = Modifier.padding(top = 8.dp)) {
                            Text(permissionLabel(permission))
                            Text(
                                permissionDescription(permission),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.trim().isNotEmpty(),
                onClick = { onConfirm(name.trim(), permissions, enabled) },
                modifier = Modifier.testTag("mcp:token_save"),
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun permissionLabel(name: String): String = stringResource(
    when (name) {
        "context" -> R.string.mcp_permission_context
        "filesystem" -> R.string.mcp_permission_filesystem
        "command" -> R.string.mcp_permission_command
        "network" -> R.string.mcp_permission_network
        "visual" -> R.string.mcp_permission_visual
        "android" -> R.string.mcp_permission_android
        "automation" -> R.string.mcp_permission_automation
        else -> R.string.mcp_permission_task_control
    },
)

@Composable
private fun permissionDescription(name: String): String = stringResource(
    when (name) {
        "context" -> R.string.mcp_permission_context_desc
        "filesystem" -> R.string.mcp_permission_filesystem_desc
        "command" -> R.string.mcp_permission_command_desc
        "network" -> R.string.mcp_permission_network_desc
        "visual" -> R.string.mcp_permission_visual_desc
        "android" -> R.string.mcp_permission_android_desc
        "automation" -> R.string.mcp_permission_automation_desc
        else -> R.string.mcp_permission_task_control_desc
    },
)

private fun listenerReason(settings: McpSettingsView): Int? = when (settings.reason) {
    "MCP_LISTENER_FAILED" -> R.string.reason_mcp_listener_failed
    "FGS_START_REJECTED" -> R.string.reason_fgs_start_rejected
    else -> null
}

/** The single tunnel-state wording, shared by the agent-connection list and the tunnel page. */
internal fun tunnelStatusLabel(settings: TunnelSettingsView?): Int = when {
    settings == null || !settings.configured -> R.string.tunnel_state_not_configured
    settings.state == TunnelRuntimeState.Running -> R.string.mcp_state_running
    settings.state == TunnelRuntimeState.Connecting -> R.string.tunnel_state_connecting
    settings.state == TunnelRuntimeState.Failed -> R.string.task_state_failed
    else -> R.string.mcp_state_off
}

private const val MASKED_TOKEN = "••••••••••••"

/** Marked sensitive so the system clipboard preview does not show the token it carries. */
private fun sensitiveClip(label: String, text: String): ClipData =
    ClipData.newPlainText(label, text).apply {
        description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
