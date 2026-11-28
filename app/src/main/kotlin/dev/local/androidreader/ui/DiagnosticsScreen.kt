package dev.local.androidreader.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.local.androidreader.diagnostics.DiagnosticLog
import dev.local.androidreader.diagnostics.LibraryCheck
import dev.local.androidreader.ui.theme.ReaderTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Shows the diagnostic log full screen, with buttons to copy it, check the library and clear it. */
@Composable
fun DiagnosticLogDialog(libraryDir: File, onDismiss: () -> Unit) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var text by remember { mutableStateOf("") }
  var checking by remember { mutableStateOf(false) }
  LaunchedEffect(Unit) { text = withContext(Dispatchers.IO) { DiagnosticLog.text() } }

  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    DiagnosticLogContent(
      text = text,
      checking = checking,
      onCopy = { copyToClipboard(context, text) },
      onCheck = {
        scope.launch {
          checking = true
          val report = withContext(Dispatchers.IO) { LibraryCheck.run(libraryDir) }
          text = withContext(Dispatchers.IO) { DiagnosticLog.text() }
          checking = false
          Toast.makeText(context, report.summary, Toast.LENGTH_LONG).show()
        }
      },
      onClear = {
        DiagnosticLog.clear()
        text = ""
      },
      onDismiss = onDismiss,
    )
  }
}

@Composable
private fun DiagnosticLogContent(
  text: String,
  checking: Boolean,
  onCopy: () -> Unit,
  onCheck: () -> Unit,
  onClear: () -> Unit,
  onDismiss: () -> Unit,
) {
  val lines = remember(text) { text.trimEnd().lines().filter { it.isNotEmpty() } }
  val list = rememberLazyListState()
  // The newest entries are at the bottom, and they are what the user came to see.
  LaunchedEffect(lines.size) { if (lines.isNotEmpty()) list.scrollToItem(lines.lastIndex) }

  Surface(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Diagnostic log", style = MaterialTheme.typography.titleLarge)
        TextButton(onClick = onDismiss) { Text("Close") }
      }
      Text(
        "A record of downloads, imports and files that would not open. It stays on this phone and is only shared " +
          "if you copy it. It lists file names and the names of download sites, never passwords or cookies.",
        style = MaterialTheme.typography.bodySmall,
      )
      Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Button(onClick = onCopy, enabled = lines.isNotEmpty()) { Text("Copy all") }
        OutlinedButton(onClick = onCheck, enabled = !checking) { Text(if (checking) "Checking…" else "Check library") }
        OutlinedButton(onClick = onClear, enabled = lines.isNotEmpty()) { Text("Clear") }
      }
      HorizontalDivider()
      if (lines.isEmpty()) {
        Text("Nothing has been logged yet.", modifier = Modifier.padding(top = 16.dp))
      } else {
        LazyColumn(Modifier.fillMaxSize(), state = list) {
          items(lines) { line -> Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp) }
        }
      }
    }
  }
}

private fun copyToClipboard(context: Context, text: String) {
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
  val copied = runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("Open Reader log", text)) }.isSuccess
  // Android 13 and later show their own confirmation when something is copied.
  if (!copied) Toast.makeText(context, "Could not copy the log", Toast.LENGTH_LONG).show()
  else if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Log copied", Toast.LENGTH_SHORT).show()
}

@Preview
@Composable
private fun DiagnosticLogPreview() {
  ReaderTheme {
    DiagnosticLogContent(
      text =
        "11-28 10:45:12.123 [import] \"Example 001.cbr\" arrived as \"abc\" 1234 bytes, starts [52 61 72 21] = RAR\n" +
          "11-28 10:45:13.004 [reader] Could not open \"Example 001.cbz\"\n    java.util.zip.ZipException: zip END header not found",
      checking = false,
      onCopy = {},
      onCheck = {},
      onClear = {},
      onDismiss = {},
    )
  }
}
