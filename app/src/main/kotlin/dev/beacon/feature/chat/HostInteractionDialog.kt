package dev.beacon.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.beacon.core.chat.HostInteractionRequest
import dev.beacon.core.chat.WebpageUrls
import dev.beacon.core.chat.displayToolArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Native counterpart of Chat.svelte's EventConfirmDialog and
 * ElicitationDialog. The callback always resolves the original socket ack. */
@Composable
fun HostInteractionDialog(
    request: HostInteractionRequest,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onInput: (String) -> Unit,
    onElicitation: (String, JsonObject?) -> Unit,
    /** Return true only when the external link was launched successfully. */
    onOpenLink: (String) -> Boolean = { false },
) {
    when (request.type) {
        "request:elicitation" -> ElicitationDialogContent(
            request = request,
            onCancel = onCancel,
            onResponse = onElicitation,
            onOpenLink = onOpenLink,
        )
        "input" -> InputDialogContent(
            request = request,
            onCancel = onCancel,
            onSubmit = onInput,
        )
        else -> ConfirmationDialogContent(
            request = request,
            onCancel = onCancel,
            onConfirm = onConfirm,
        )
    }
}

@Composable
private fun ConfirmationDialogContent(
    request: HostInteractionRequest,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val call = request.toolCall
    val name = call?.get("name")?.let { (it as? JsonPrimitive)?.content }
    val arguments = displayToolArguments(call)
    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Column {
                Text(
                    request.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (name != null) {
                    Text(
                        name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (request.message.isNotBlank()) Text(request.message)
                if (arguments.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        arguments,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) { Text(if (call != null) "Approve" else "Confirm") }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(if (call != null) "Reject" else "Cancel") }
        },
    )
}

@Composable
private fun InputDialogContent(
    request: HostInteractionRequest,
    onCancel: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val config = request.payload["input"] as? JsonObject
    val options = inputOptions(config?.get("options") ?: request.payload["options"])
    val initial = (config?.get("value") ?: request.payload["value"])
        ?.let { (it as? JsonPrimitive)?.content }.orEmpty()
    var value by remember(request.id) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(request.title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (request.message.isNotBlank()) {
                    Text(request.message)
                    Spacer(Modifier.height(10.dp))
                }
                if (options.isEmpty()) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = { Text(request.payload["placeholder"]?.let { (it as? JsonPrimitive)?.content } ?: "Value") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    options.forEach { option ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { value = option.value }
                                .padding(vertical = 4.dp),
                        ) {
                            RadioButton(selected = value == option.value, onClick = { value = option.value })
                            Spacer(Modifier.width(6.dp))
                            Text(option.label)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSubmit(value) }, enabled = value.isNotBlank()) { Text("Submit") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

@Composable
private fun ElicitationDialogContent(
    request: HostInteractionRequest,
    onCancel: () -> Unit,
    onResponse: (String, JsonObject?) -> Unit,
    onOpenLink: (String) -> Boolean,
) {
    val schema = (request.payload["requestedSchema"] as? JsonObject)
        ?: (request.payload["requested_schema"] as? JsonObject)
    val fields = schema?.get("properties").let { properties ->
        (properties as? JsonObject)?.entries.orEmpty().mapNotNull { (name, value) ->
            (value as? JsonObject)?.let { name to it }
        }
    }
    val required = (schema?.get("required") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
    val initial = fields.associate { (name, field) ->
        name to (field["default"] as? JsonPrimitive)?.content.orEmpty()
    }
    val values = remember(request.id) {
        mutableStateMapOf<String, String>().apply { putAll(initial) }
    }
    val supported = fields.all { (_, field) -> supportedField(field) }
    val urlMode = (request.payload["mode"] as? JsonPrimitive)?.content == "url"
    val url = (request.payload["url"] as? JsonPrimitive)?.content.orEmpty()
    val canOpenUrl = WebpageUrls.isValidHttpUrl(url)
    val canSubmit = supported && fields.all { (name, _) -> name !in required || values[name].orEmpty().isNotBlank() }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(request.title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (request.message.isNotBlank()) {
                    Text(request.message)
                    Spacer(Modifier.height(10.dp))
                }
                if (urlMode) {
                    Text("Open this link to continue:", style = MaterialTheme.typography.bodySmall)
                    Text(url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                } else if (!supported) {
                    Text("This server request uses an unsupported input format.")
                } else {
                    fields.forEach { (name, field) ->
                        ElicitationField(
                            name = name,
                            field = field,
                            required = name in required,
                            value = values[name].orEmpty(),
                            onValueChange = { values[name] = it },
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        },
        confirmButton = {
            if (!urlMode && supported) {
                Button(
                    onClick = { onResponse("accept", elicitationContent(fields, values)) },
                    enabled = canSubmit,
                ) { Text("Submit") }
            } else if (urlMode) {
                Button(
                    onClick = {
                        // Do not resolve the server's ack unless Android
                        // actually launched the external link.
                        if (onOpenLink(url)) onResponse("accept", null)
                    },
                    enabled = canOpenUrl,
                ) { Text("Open link") }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onCancel) { Text("Cancel") }
                TextButton(onClick = { onResponse("decline", null) }) { Text("Decline") }
            }
        },
    )
}

@Composable
private fun ElicitationField(
    name: String,
    field: JsonObject,
    required: Boolean,
    value: String,
    onValueChange: (String) -> Unit,
) {
    val title = (field["title"] as? JsonPrimitive)?.content ?: name
    val description = (field["description"] as? JsonPrimitive)?.content
    val type = (field["type"] as? JsonPrimitive)?.content.orEmpty()
    val options = elicitationOptions(field)
    Column(Modifier.fillMaxWidth()) {
        Text(if (required) "$title *" else title, style = MaterialTheme.typography.labelMedium)
        if (!description.isNullOrBlank()) {
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when {
            type == "boolean" -> Row(verticalAlignment = Alignment.CenterVertically) {
                listOf("true" to "Yes", "false" to "No").forEach { (optionValue, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onValueChange(optionValue) }) {
                        RadioButton(selected = value == optionValue, onClick = { onValueChange(optionValue) })
                        Text(label)
                    }
                }
            }
            options.isNotEmpty() -> options.forEach { option ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onValueChange(option.value) }) {
                    RadioButton(selected = value == option.value, onClick = { onValueChange(option.value) })
                    Spacer(Modifier.width(6.dp))
                    Text(option.label)
                }
            }
            else -> OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                label = { Text(if (type == "array") "Comma-separated values" else title) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private data class Option(val label: String, val value: String)

private fun inputOptions(value: JsonElement?): List<Option> =
    (value as? JsonArray).orEmpty().mapNotNull { raw ->
        when (raw) {
            is JsonPrimitive -> Option(raw.content, raw.content)
            is JsonObject -> {
                val optionValue = (raw["value"] as? JsonPrimitive)?.content
                    ?: (raw["const"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                Option((raw["label"] as? JsonPrimitive)?.content ?: optionValue, optionValue)
            }
            else -> null
        }
    }

private fun elicitationOptions(field: JsonObject): List<Option> {
    val enumValues = field["enum"] as? JsonArray
    if (enumValues != null) {
        val names = (field["enumNames"] as? JsonArray).orEmpty()
        return enumValues.mapIndexedNotNull { index, raw ->
            val value = (raw as? JsonPrimitive)?.content ?: return@mapIndexedNotNull null
            Option((names.getOrNull(index) as? JsonPrimitive)?.content ?: value, value)
        }
    }
    val alternatives = (field["oneOf"] as? JsonArray) ?: (field["anyOf"] as? JsonArray)
    return alternatives.orEmpty().mapNotNull { raw ->
        val option = raw as? JsonObject ?: return@mapNotNull null
        val value = (option["const"] as? JsonPrimitive)?.content ?: return@mapNotNull null
        Option((option["title"] as? JsonPrimitive)?.content ?: value, value)
    }
}

private fun supportedField(field: JsonObject): Boolean {
    val type = (field["type"] as? JsonPrimitive)?.content.orEmpty()
    return type in setOf("string", "number", "integer", "boolean", "array") ||
        elicitationOptions(field).isNotEmpty()
}

private fun elicitationContent(
    fields: List<Pair<String, JsonObject>>,
    values: Map<String, String>,
): JsonObject? {
    val content = buildJsonObject {
        fields.forEach { (name, field) ->
            val raw = values[name].orEmpty()
            if (raw.isBlank()) return@forEach
            val type = (field["type"] as? JsonPrimitive)?.content.orEmpty()
            val value: JsonElement = when (type) {
                "boolean" -> when (raw) {
                    "true" -> JsonPrimitive(true)
                    "false" -> JsonPrimitive(false)
                    else -> return@forEach
                }
                "integer" -> raw.toLongOrNull()?.let(::JsonPrimitive) ?: return@forEach
                "number" -> raw.toDoubleOrNull()?.let(::JsonPrimitive) ?: return@forEach
                "array" -> JsonArray(raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map(::JsonPrimitive))
                else -> JsonPrimitive(raw)
            }
            put(name, value)
        }
    }
    return content
}
