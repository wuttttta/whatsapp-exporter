package io.github.wuttttta.waexporter.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.text.format.DateUtils
import android.text.format.Formatter
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wuttttta.waexporter.Backups
import io.github.wuttttta.waexporter.BrowseState
import io.github.wuttttta.waexporter.DoneInfo
import io.github.wuttttta.waexporter.ExportFilesProvider
import io.github.wuttttta.waexporter.ExportViewModel
import io.github.wuttttta.waexporter.OutputKind
import io.github.wuttttta.waexporter.UiState
import io.github.wuttttta.waexporter.export.ExportProgress
import io.github.wuttttta.waexporter.export.Phase
import java.text.DateFormat
import java.util.Date

const val PRIVACY_LINE = "Exports contain other people's messages too. Keep them private."

@Composable
fun AppScreen(vm: ExportViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            val browse = s.browse
            when {
                browse?.openPath != null -> ChatViewer(browse, onBack = { vm.openChat(null) })
                browse != null -> ChatList(browse, onOpen = vm::openChat, onBack = vm::closeBrowse)
                s.running -> RunningScreen(s.progress, onCancel = vm::cancel)
                s.done != null -> DoneScreen(s.done!!, s, vm)
                else -> SetupScreen(s, vm)
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Muted(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun CheckRow(text: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = onChange, enabled = enabled)
        Text(text, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SetupScreen(s: UiState, vm: ExportViewModel) {
    val ctx = LocalContext.current
    var showKey by remember { mutableStateOf(false) }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::folderPicked) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::filePicked) }
    val pickKeyFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::keyFilePicked) }
    val pickOutFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            runCatching { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            vm.start(it)
        }
    }
    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let(vm::start) }
    val pickBrowse = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::browsePicked) }
    val askContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.update { it.copy(useContacts = granted) }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text("Chat Exporter", style = MaterialTheme.typography.headlineSmall)
        Muted("Exports all your chats from a WhatsApp backup at once. Unofficial tool, not affiliated with WhatsApp or Meta.")
        Spacer(Modifier.height(4.dp))
        Text("\uD83D\uDD12 Works offline: the app has no internet permission. The key and your chats stay on this phone.",
            style = MaterialTheme.typography.bodySmall)

        s.error?.let { err ->
            Card(Modifier.fillMaxWidth().padding(top = 8.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(err, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer)
                    TextButton(onClick = { vm.update { it.copy(error = null) } }) { Text("OK") }
                }
            }
        }

        Section("1. Make the backup in WhatsApp") {
            Text("Settings › Chats › Chat backup › End-to-end encrypted backup › Turn on, and choose " +
                "\"Use 64-digit encryption key instead\". Write the key down, then tap Back up.",
                style = MaterialTheme.typography.bodyMedium)
            Muted("This writes msgstore.db.crypt15 to Android/media/com.whatsapp/WhatsApp/Databases. Back up again whenever you want a fresh export.")
        }

        Section("2. Backup") {
            Button(onClick = { pickFolder.launch(Backups.initialUri(business = false)) }) { Text("Choose the WhatsApp folder") }
            Muted("In the picker, go to Android › media › com.whatsapp › WhatsApp and tap \"Use this folder\". " +
                "(WhatsApp Business: com.whatsapp.w4b › WhatsApp Business.) Android 11 and newer block Android/data, " +
                "but allow Android/media, which is where WhatsApp keeps its backup. On Android 10 and older the folder may be WhatsApp at the top of the storage.")
            TextButton(onClick = { pickFile.launch(arrayOf("*/*")) }) { Text("Or pick the backup file itself") }
            if (s.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
            s.folder?.backups?.forEachIndexed { i, b ->
                Row(
                    Modifier.fillMaxWidth().selectable(selected = s.selected == i) { vm.update { it.copy(selected = i) } },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = s.selected == i, onClick = { vm.update { it.copy(selected = i) } })
                    Column {
                        Text(b.name, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        Muted(describeBackup(ctx, b.size, b.modified, latest = i == 0))
                    }
                }
            }
            s.singleFile?.let { f ->
                Text(f.name, fontFamily = FontFamily.Monospace)
                if (f.size > 0) Muted(Formatter.formatFileSize(ctx, f.size))
            }
            s.sourceNote?.let { Muted(it) }
        }

        Section("3. The 64-digit key") {
            OutlinedTextField(
                value = s.keyText,
                onValueChange = { v -> vm.update { it.copy(keyText = v, keyFromVault = false) } },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Key") },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                supportingText = {
                    val digits = s.keyText.count { it.isLetterOrDigit() }
                    Text(if (s.keyValid) "Key looks right" else "$digits of 64 digits (spaces are fine)")
                },
                isError = s.keyText.isNotBlank() && !s.keyValid,
                minLines = 2,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val clip = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                    val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                    if (text != null) vm.update { it.copy(keyText = text.trim(), keyFromVault = false) }
                }) { Text("Paste") }
                OutlinedButton(onClick = { pickKeyFile.launch(arrayOf("*/*")) }) { Text("From file") }
                TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "Hide" else "Show") }
            }
            Muted("\"From file\" reads a text file with the key, or WhatsApp's encrypted_backup.key.")
            CheckRow("Remember the key on this phone", s.remember) { v -> vm.update { it.copy(remember = v) } }
            Muted(if (s.keyFromVault) "Saved key loaded. It is stored encrypted with the Android Keystore."
                  else "Off by default. If on, the key is stored encrypted with the Android Keystore, after it has worked once.")
            if (s.keyFromVault) TextButton(onClick = vm::forgetSavedKey) { Text("Forget the saved key") }
        }

        Section("4. What to export") {
            CheckRow("HTML: readable on the phone, in any browser", s.html) { v -> vm.update { it.copy(html = v) } }
            CheckRow("JSON: for programs", s.json) { v -> vm.update { it.copy(json = v) } }
            CheckRow("TXT: plain text, like WhatsApp's own export", s.txt) { v -> vm.update { it.copy(txt = v) } }
            CheckRow("Copy photos, videos, voice notes and documents", s.copyMedia && s.canCopyMedia, enabled = s.canCopyMedia) { v ->
                vm.update { it.copy(copyMedia = v) }
            }
            if (!s.canCopyMedia) Muted("Needs the WhatsApp folder picked in step 2.") else Muted("Can make the export as big as WhatsApp's Media folder.")
            CheckRow("Show names from my contacts", s.useContacts) { v ->
                if (v && ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                    askContacts.launch(Manifest.permission.READ_CONTACTS)
                } else vm.update { it.copy(useContacts = v) }
            }
            Muted("WhatsApp's database has no names for private chats; without this they show phone numbers. Contacts are read on the phone and not saved.")
        }

        Section("5. Where to save") {
            listOf(OutputKind.FOLDER to "A folder (you can browse it in this app)", OutputKind.ZIP to "A ZIP file (easy to move; unzip to read)").forEach { (kind, label) ->
                Row(Modifier.fillMaxWidth().selectable(s.output == kind) { vm.update { it.copy(output = kind) } }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = s.output == kind, onClick = { vm.update { it.copy(output = kind) } })
                    Text(label)
                }
            }
            Muted("You choose the place next, for example Documents or Download. A new folder \"WhatsApp export <date>\" is made inside it.")
        }

        Spacer(Modifier.height(6.dp))
        Button(
            onClick = {
                when (s.output) {
                    OutputKind.FOLDER -> pickOutFolder.launch(null)
                    OutputKind.ZIP -> pickZip.launch("whatsapp-export-${java.time.LocalDate.now()}.zip")
                }
            },
            enabled = s.canStart,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Export all chats") }
        Spacer(Modifier.height(4.dp))
        Text(PRIVACY_LINE, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            s.lastExport?.let { (tree, dir) -> OutlinedButton(onClick = { vm.openBrowse(tree, dir) }) { Text("Browse last export") } }
            OutlinedButton(onClick = { pickBrowse.launch(null) }) { Text("Open an export folder") }
        }
        Spacer(Modifier.height(10.dp))
        Muted("Decryption ported from wa-crypt-tools (GPL-3.0, ElDavoo); message parsing from WhatsApp-Chat-Exporter (MIT, KnugiHK). " +
            "This app is GPL-3.0: github.com/wuttttta/whatsapp-exporter")
        Spacer(Modifier.height(16.dp))
    }
}

private fun describeBackup(ctx: Context, size: Long, modified: Long, latest: Boolean): String {
    val parts = mutableListOf<String>()
    if (latest) parts += "newest"
    if (modified > 0) parts += DateUtils.formatDateTime(ctx, modified, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR)
    if (size > 0) parts += Formatter.formatFileSize(ctx, size)
    return parts.joinToString(" · ")
}

@Composable
private fun RunningScreen(p: ExportProgress?, onCancel: () -> Unit) {
    // Exports of big backups take minutes; keep the screen (and so the app) awake meanwhile.
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        val (title, detail) = when (p?.phase) {
            Phase.DECRYPTING, null -> "Decrypting the backup…" to (p?.let {
                if (it.total > 0) "${Formatter.formatFileSize(ctx, it.done)} of ${Formatter.formatFileSize(ctx, it.total)}" else Formatter.formatFileSize(ctx, it.done)
            } ?: "")
            Phase.READING -> "Reading the chat list…" to ""
            Phase.INDEXING_MEDIA -> "Looking at media files…" to ""
            Phase.EXPORTING -> "Exporting chats…" to "${p.done} of ${p.total} messages" + (p.detail?.let { "\n$it" } ?: "")
            Phase.FINISHING -> "Writing the index and call log…" to ""
        }
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(12.dp))
        if (p != null && p.total > 0) {
            LinearProgressIndicator(progress = { (p.done.toFloat() / p.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(8.dp))
        Text(detail, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(16.dp))
        Muted("Keep the app open until it finishes. The decrypted copy stays in the app's private storage and is deleted at the end.")
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun DoneScreen(d: DoneInfo, s: UiState, vm: ExportViewModel) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Done", style = MaterialTheme.typography.headlineSmall)
        Text("${d.chats} chats and ${d.messages} messages exported" + (if (d.calls > 0) ", plus ${d.calls} calls." else "."))
        Text("Saved to: ${d.location}", fontWeight = FontWeight.Medium)
        if (s.output == OutputKind.ZIP) Muted("The ZIP is in the folder you chose. Unzip it (Files app › tap the ZIP › Extract) and open index.html to read it.")
        else Muted("Open index.html in that folder with a browser, or browse it here.")
        if (s.copyMedia) Text("${d.mediaCopied} media files copied" + if (d.mediaMissing > 0) ", ${d.mediaMissing} were no longer on the phone." else ".")
        Text(if (d.tempDeleted) "\u2713 The decrypted temporary files were deleted." else "Some temporary files could not be deleted; they will be removed the next time the app starts.")
        Text(PRIVACY_LINE, fontWeight = FontWeight.Medium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            s.lastExport?.takeIf { s.output == OutputKind.FOLDER }?.let { (tree, dir) ->
                Button(onClick = { vm.openBrowse(tree, dir) }) { Text("Browse chats") }
            }
            OutlinedButton(onClick = vm::reset) { Text("Back") }
        }
    }
}

@Composable
private fun ChatList(b: BrowseState, onOpen: (String?) -> Unit, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    var query by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("\u2190 Back") }
            Column(Modifier.weight(1f)) {
                Text("${b.chats.size} chats", style = MaterialTheme.typography.titleMedium)
                if (b.title.isNotBlank()) Muted("exported ${b.title}")
            }
        }
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp), label = { Text("Search chats") }, singleLine = true)
        Muted("   $PRIVACY_LINE")
        LazyColumn(Modifier.fillMaxSize()) {
            b.callsHtml?.let { calls ->
                item {
                    Column(Modifier.fillMaxWidth().clickable { onOpen(calls) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text("\uD83D\uDCDE Calls", style = MaterialTheme.typography.bodyLarge)
                    }
                    HorizontalDivider()
                }
            }
            items(b.chats.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }) { c ->
                Column(
                    Modifier.fillMaxWidth().clickable(enabled = c.html != null) { onOpen(c.html) }.padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text(c.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val last = c.last?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
                    Muted(listOfNotNull("${c.messages} messages", last, c.kind.takeIf { it == "group" }).joinToString(" · ") +
                        if (c.html == null) " · no HTML in this export" else "")
                }
                HorizontalDivider()
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ChatViewer(b: BrowseState, onBack: () -> Unit) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    BackHandler {
        val w = webView
        if (w != null && w.canGoBack()) w.goBack() else onBack()
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("\u2190 Chats") }
            Spacer(Modifier.width(4.dp))
            Muted(PRIVACY_LINE)
        }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = true
                    settings.blockNetworkLoads = true
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val url = request.url
                            if (url.scheme == "content" && url.authority == "${c.packageName}.exportfiles") return false
                            // geo: and web links go to other apps; this one stays offline.
                            try {
                                c.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: ActivityNotFoundException) {
                            }
                            return true
                        }
                    }
                    loadUrl(ExportFilesProvider.uri(c, b.openPath!!).toString())
                    webView = this
                }
            },
        )
    }
}
