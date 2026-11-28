package tech.capullo.tubecapullo.ui.debug

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import tech.capullo.tubecapullo.agent.AgentRuntime
import tech.capullo.tubecapullo.agent.Artifacts
import tech.capullo.tubecapullo.agent.ChatItem
import tech.capullo.tubecapullo.agent.EnvStatus
import tech.capullo.tubecapullo.agent.ModelSettings
import tech.capullo.tubecapullo.agent.SetupSnapshot
import tech.capullo.tubecapullo.agent.Step
import tech.capullo.tubecapullo.agent.StepStatus
import javax.inject.Inject

private const val SETUP_LOG_LINES = 80

/**
 * Measured on an SM-A730F (arm64) with OpenCode 1.19.6: Alpine, its apk packages, OpenCode, and the
 * packages OpenCode installs on its first run.
 */
private const val SETUP_SIZE = "Downloads about 190 MB (Alpine, OpenCode and their packages); about 365 MB on disk."

@HiltViewModel
class AgentDebugViewModel @Inject constructor(
    private val agent: AgentRuntime,
) : ViewModel() {
    val setup = agent.setup
    val chat = agent.chat
    val status = agent.status
    val running = agent.running

    val model: String get() = agent.settings.model

    val hasKey: Boolean get() = agent.settings.hasKey()

    fun startSetup() {
        agent.startSetup()
    }

    fun cancel() = agent.cancel()

    fun wipe() {
        agent.wipe()
    }

    fun send(prompt: String) {
        agent.send(prompt)
    }

    fun newSession() {
        agent.newSession()
    }

    fun saveModel(model: String, key: String) {
        agent.saveModel(model)
        if (key.isNotBlank()) agent.saveKey(key)
    }

    fun removeKey() = agent.saveKey("")
}

/**
 * The OpenCode agent's debug surface: the state of its Linux environment (set up, repair, delete,
 * the steps of the last setup), the model it talks to, and the conversation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentDebugScreen(onBack: () -> Unit, viewModel: AgentDebugViewModel = hiltViewModel()) {
    BackHandler(onBack = onBack)
    val setup by viewModel.setup.collectAsStateWithLifecycle()
    val chat by viewModel.chat.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val running by viewModel.running.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }
    var expandedTool by rememberSaveable { mutableStateOf<String?>(null) }
    var showModel by rememberSaveable { mutableStateOf(false) }
    var confirmWipe by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = { Text("Agent debug") },
                actions = {
                    IconButton(
                        onClick = viewModel::newSession,
                        enabled = chat.sessionId != null && running == null,
                    ) {
                        Icon(Icons.Default.RestartAlt, contentDescription = "New session")
                    }
                    IconButton(onClick = { showModel = true }) {
                        Icon(Icons.Default.Tune, contentDescription = "Model and API key")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            EnvironmentSection(
                status = status,
                setup = setup,
                running = running,
                onStartSetup = viewModel::startSetup,
                onStop = viewModel::cancel,
                onDelete = { confirmWipe = true },
            )
            HorizontalDivider()
            // Above the conversation, not under it: this window doesn't resize for the keyboard.
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                label = { Text("Message the agent") },
                supportingText = { Text(viewModel.model) },
                maxLines = 4,
                readOnly = running != null,
                trailingIcon = {
                    IconButton(
                        onClick = {
                            viewModel.send(input)
                            input = ""
                        },
                        enabled = status.ready && running == null && input.isNotBlank(),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (status.ready && running == null && input.isNotBlank()) {
                            viewModel.send(input)
                            input = ""
                        }
                    },
                ),
            )
            val listState = rememberLazyListState()
            LaunchedEffect(chat.items.size, chat.running) {
                if (chat.items.isEmpty()) return@LaunchedEffect
                // Once the list has placed the new entry.
                withFrameNanos { }
                listState.scrollToItem(chat.items.lastIndex)
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(chat.items, key = { it.id }) { item ->
                    ConversationItem(
                        item = item,
                        expanded = expandedTool == item.id,
                        onToggle = { expandedTool = if (expandedTool == item.id) null else item.id },
                    )
                }
                if (chat.running) {
                    item {
                        Row(
                            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Working", Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }

    if (showModel) {
        ModelDialog(
            model = viewModel.model,
            hasKey = viewModel.hasKey,
            onSave = { model, key ->
                viewModel.saveModel(model, key)
                showModel = false
            },
            onRemoveKey = viewModel::removeKey,
            onDismiss = { showModel = false },
        )
    }
    if (confirmWipe) {
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            title = { Text("Delete the Linux environment?") },
            text = { Text("Removes Alpine, OpenCode and the conversation. About 365 MB are freed; Set up downloads them again.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmWipe = false
                        viewModel.wipe()
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun EnvironmentSection(
    status: EnvStatus,
    setup: SetupSnapshot,
    running: String?,
    onStartSetup: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit,
) {
    var showLog by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            when {
                !status.supported -> "Unsupported on this device: the agent needs an arm64-v8a or x86_64 Android"
                status.ready ->
                    "Alpine ${Artifacts.ALPINE_VERSION} · OpenCode ${Artifacts.OPENCODE_VERSION} · " +
                        "PRoot seccomp ${if (status.seccomp) "on" else "off"}"
                else -> "Linux environment not set up"
            },
            style = MaterialTheme.typography.titleSmall,
        )
        if (!status.ready) {
            Text(
                SETUP_SIZE,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        // The row keeps its height while a job runs, so that Stop does not move what is below it.
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onStartSetup, enabled = status.supported && running == null) {
                Text(if (status.bootstrapped) "Repair" else "Set up")
            }
            if (status.bootstrapped) {
                TextButton(onClick = onDelete, enabled = running == null) { Text("Delete") }
            }
            if (running != null) OutlinedButton(onClick = onStop) { Text("Stop") }
        }
        // After a clean setup the steps would only repeat the headline; keep them for a running or failed one.
        if (setup.steps.isNotEmpty() && setup.pass != true) {
            for (step in setup.steps) StepRow(step)
            TextButton(onClick = { showLog = !showLog }) {
                Text(if (showLog) "Hide log" else "Show log")
            }
            if (showLog) {
                SelectionContainer {
                    Text(
                        setup.log.takeLast(SETUP_LOG_LINES).joinToString("\n"),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}

@Composable
private fun StepRow(step: Step) {
    val (icon, tint) = when (step.status) {
        StepStatus.PASS -> Icons.Default.CheckCircle to MaterialTheme.colorScheme.primary
        StepStatus.WARN -> Icons.Default.Warning to MaterialTheme.colorScheme.tertiary
        StepStatus.FAIL -> Icons.Default.Error to MaterialTheme.colorScheme.error
        StepStatus.SKIP -> Icons.Default.RemoveCircleOutline to MaterialTheme.colorScheme.onSurfaceVariant
        StepStatus.RUNNING, StepStatus.PENDING -> null to MaterialTheme.colorScheme.onSurfaceVariant
    }
    ListItem(
        leadingContent = {
            if (icon != null) {
                Icon(icon, contentDescription = step.status.name, tint = tint, modifier = Modifier.size(22.dp))
            } else if (step.status == StepStatus.RUNNING) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Spacer(Modifier.size(22.dp))
            }
        },
        headlineContent = { Text(step.title, style = MaterialTheme.typography.bodyMedium) },
        supportingContent = {
            if (step.detail.isNotEmpty()) {
                Text("${step.detail} · ${step.ms} ms", style = MaterialTheme.typography.bodySmall)
            }
        },
    )
}

@Composable
private fun ConversationItem(item: ChatItem, expanded: Boolean, onToggle: () -> Unit) {
    val padding = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    when (item) {
        is ChatItem.User -> Column(padding) {
            Label("You")
            Text(item.text, style = MaterialTheme.typography.bodyMedium)
        }

        is ChatItem.AgentText -> Column(padding) {
            Label("Agent")
            SelectionContainer { Text(item.text, style = MaterialTheme.typography.bodyMedium) }
        }

        is ChatItem.Tool -> Column(
            Modifier
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            Text(
                "${item.tool}: ${item.title}",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
            )
            val state = buildString {
                append(item.status)
                if (item.exit != null) append(" · exit ${item.exit}")
                append(" · ${if (expanded) "hide" else "show"} output")
            }
            Text(state, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (expanded) {
                SelectionContainer {
                    Text(
                        item.output.ifBlank { "(no output)" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        is ChatItem.Notice -> Text(
            item.text,
            style = MaterialTheme.typography.bodySmall,
            color = if (item.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = padding,
        )
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ModelDialog(
    model: String,
    hasKey: Boolean,
    onSave: (model: String, key: String) -> Unit,
    onRemoveKey: () -> Unit,
    onDismiss: () -> Unit,
) {
    var modelField by rememberSaveable(model) { mutableStateOf(model) }
    var key by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Model and API key") },
        text = {
            Column {
                OutlinedTextField(
                    value = modelField,
                    onValueChange = { modelField = it },
                    label = { Text("Model") },
                    supportingText = { Text("An OpenCode model id, provider/model, such as ${ModelSettings.DEFAULT_MODEL}") },
                    singleLine = true,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("API key") },
                    supportingText = {
                        Text(
                            if (hasKey) {
                                "A key is stored for this provider. Leave this empty to keep it."
                            } else {
                                "No key is stored: only OpenCode's free models answer."
                            },
                        )
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(modelField, key) }, enabled = modelField.isNotBlank()) { Text("Save") }
        },
        dismissButton = {
            Row {
                if (hasKey) TextButton(onClick = onRemoveKey) { Text("Remove key") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
