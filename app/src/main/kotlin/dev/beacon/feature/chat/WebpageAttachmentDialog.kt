package dev.beacon.feature.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Attach one or more webpages using Open WebUI's newline-separated URL input. */
@Composable
fun WebpageAttachmentDialog(
    onDismiss: () -> Unit,
    onSubmit: (String) -> Boolean,
) {
    var urls by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Attach webpage") },
        text = {
            OutlinedTextField(
                value = urls,
                onValueChange = {
                    urls = it
                    error = null
                },
                label = { Text("Webpage URLs") },
                placeholder = { Text("https://example.com") },
                supportingText = error?.let { { Text(it) } },
                isError = error != null,
                minLines = 3,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    if (onSubmit(urls)) {
                        onDismiss()
                    } else {
                        error = "Enter at least one valid HTTP or HTTPS URL."
                    }
                },
            ) {
                Text("Add", color = MaterialTheme.colorScheme.onPrimary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
