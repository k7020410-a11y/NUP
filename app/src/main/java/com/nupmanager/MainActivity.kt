package com.nupmanager

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF6C5CE7),
                    secondary = Color(0xFFA29BFE),
                    background = Color(0xFF1E1E2E),
                    surface = Color(0xFF2A2B3D),
                    onPrimary = Color.White,
                    onBackground = Color(0xFFE2E8F0),
                    onSurface = Color(0xFFE2E8F0)
                )
            ) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    NupManagerScreen()
                }
            }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun NupManagerScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initialExtractionJob = remember { ExtractionJobStore.load(context) }

    var inputFolderUri by remember { mutableStateOf<Uri?>(null) }
    var inputFolderName by remember { mutableStateOf<String?>(null) }
    var nupFileUri by remember { mutableStateOf(initialExtractionJob?.sourceUri?.let(Uri::parse)) }
    var nupFileName by remember { mutableStateOf(if (initialExtractionJob == null) null else "Restored NUP selection") }
    var extractFolderUri by remember { mutableStateOf(initialExtractionJob?.destinationUri?.let(Uri::parse)) }
    var extractFolderName by remember { mutableStateOf(if (initialExtractionJob == null) null else "Restored destination") }
    var explorerNupUri by remember { mutableStateOf<Uri?>(null) }
    var explorerNupName by remember { mutableStateOf<String?>(null) }
    var explorerFolderUri by remember { mutableStateOf<Uri?>(null) }
    var explorerFolderName by remember { mutableStateOf<String?>(null) }
    var isWorking by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var progressText by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var layoutSession by remember { mutableStateOf<LayoutArchiveSession?>(null) }
    var layoutEntries by remember { mutableStateOf<List<LayoutArchiveSession.ArchiveEntry>>(emptyList(), referentialEqualityPolicy()) }
    var romfsCurrentPath by remember { mutableStateOf("romfs") }
    var selectedRomfsFolder by remember { mutableStateOf<String?>(null) }
    var selectedLayoutPaths by remember { mutableStateOf<Set<String>>(emptySet(), referentialEqualityPolicy()) }
    var layoutQuery by remember { mutableStateOf("") }
    var filteredLayoutQuery by remember { mutableStateOf("") }
    var layoutMatches by remember { mutableStateOf(emptyList<LayoutArchiveSession.ArchiveEntry>(), referentialEqualityPolicy()) }
    var preview by remember { mutableStateOf<AnalysisResult?>(null) }
    var activePage by remember { mutableStateOf(0) }
    var extractionJob by remember { mutableStateOf(initialExtractionJob) }
    var extractionWorkInfo by remember { mutableStateOf<WorkInfo?>(null) }
    var isCheckingExtractionWork by remember { mutableStateOf(true) }
    var extractionLog by remember { mutableStateOf("") }
    var showExtractionLog by remember { mutableStateOf(false) }
    var pendingNotificationJob by remember { mutableStateOf<ExtractionJobRecord?>(null) }
    val romfsFolders = remember(layoutEntries) { buildRomfsFolderIndex(layoutEntries) }
    val createRomfsZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val folderPath = selectedRomfsFolder
        val session = layoutSession
        if (uri != null && folderPath != null && session != null) {
            isWorking = true
            progress = 0f
            progressText = "Preparing ZIP export…"
            scope.launch {
                try {
                    val count = withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri, "w")
                            ?: throw IllegalStateException("Cannot open the selected ZIP output")
                        stream.use { output ->
                            session.writeFolderZip(folderPath, output) { current, total, path ->
                                val fraction = if (total > 0) current.toFloat() / total else 0f
                                scope.launch(Dispatchers.Main) {
                                    progress = fraction
                                    progressText = "Creating ZIP ($current / $total): $path"
                                }
                            }
                        }
                    }
                    status = "Created ZIP for $folderPath with $count files."
                    Toast.makeText(context, "ROMFS folder ZIP created", Toast.LENGTH_LONG).show()
                } catch (error: Throwable) {
                    status = "ROMFS ZIP export failed: ${error.localizedMessage ?: error.message ?: "Unknown error"}"
                } finally {
                    isWorking = false
                    progressText = ""
                }
            }
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val record = pendingNotificationJob
        pendingNotificationJob = null
        if (record != null) {
            ExtractionJobStore.enqueue(context, record)
            status = if (granted) {
                "Extraction queued. Progress appears in the notification shade under NUP extraction."
            } else {
                "Extraction queued without notification permission. It continues in the background; check Android's Task Manager, or enable notifications in Settings."
            }
        }
    }
    val extractionIsRunning = extractionWorkInfo?.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)

    LaunchedEffect(Unit) {
        while (true) {
            val info = withContext(Dispatchers.IO) {
                try { WorkManager.getInstance(context).getWorkInfosForUniqueWork(EXTRACTION_WORK_NAME).get().firstOrNull() }
                catch (_: Exception) { null }
            }
            extractionWorkInfo = info
            isCheckingExtractionWork = false
            if (info != null) {
                val current = info.progress.getInt("current", 0)
                val total = info.progress.getInt("total", 0)
                val currentBytes = info.progress.getLong("current_bytes", -1L)
                val totalBytes = info.progress.getLong("total_bytes", -1L)
                val file = info.progress.getString("file").orEmpty()
                progress = if (totalBytes > 0L && currentBytes >= 0L) currentBytes.toFloat() / totalBytes
                    else if (total > 0) current.toFloat() / total else 0f
                if (info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.ENQUEUED) {
                    progressText = if (file.isBlank()) "Extraction running in background..."
                        else if (totalBytes > 0L && currentBytes >= 0L) "Extracting ${formatBytes(currentBytes)} / ${formatBytes(totalBytes)}: $file"
                        else "Extracting ($current / $total): $file"
                } else if (info.state == WorkInfo.State.FAILED) {
                    status = "Extraction stopped. Resume is available; completed files are saved. ${info.outputData.getString("error").orEmpty()}"
                } else if (info.state == WorkInfo.State.SUCCEEDED) {
                    status = "Background extraction completed. See the log in the output folder or below."
                }
            }
            delay(1000L)
        }
    }

    LaunchedEffect(layoutQuery) {
        delay(180L)
        filteredLayoutQuery = layoutQuery
    }

    LaunchedEffect(layoutEntries, filteredLayoutQuery) {
        layoutMatches = withContext(Dispatchers.Default) {
            layoutEntries.filter { filteredLayoutQuery.isBlank() || it.path.contains(filteredLayoutQuery, true) }
        }
    }

    DisposableEffect(layoutSession) {
        val ownedSession = layoutSession
        onDispose { ownedSession?.close() }
    }

    fun startExplorer(uri: Uri) {
        explorerNupUri = uri
        explorerNupName = DocumentFile.fromSingleUri(context, uri)?.name ?: "Selected NUP"
        activePage = 1
        layoutEntries = emptyList()
        selectedLayoutPaths = emptySet()
        selectedRomfsFolder = null
        romfsCurrentPath = "romfs"
        layoutQuery = ""
        preview = null
        isWorking = true
        progress = 0f
        progressText = "Reading NUP index…"
        status = "Reading the NUP index directly (no full-file cache copy)…"
        scope.launch {
            try {
                val (opened, files) = withContext(Dispatchers.IO) {
                    val session = LayoutArchiveSession.open(context, uri)
                    session to session.files()
                }
                layoutSession = opened
                val initialSelection = withContext(Dispatchers.Default) {
                    files.asSequence().filter { it.type != "Other" }.map { it.path }.toSet()
                }
                layoutEntries = files
                selectedLayoutPaths = initialSelection
                status = if (files.isEmpty()) "NUP header and index are valid, but the directory tree contains no files."
                    else "Ready to browse ${files.size} indexed files. Large nested SARC archives open only when tapped."
            } catch (error: Throwable) {
                status = "Cannot index this NUP directly: ${error.localizedMessage ?: error.message ?: "Unknown format or storage-provider error"}"
            } finally {
                isWorking = false
                progressText = ""
            }
        }
    }

    val selectPackFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistTreePermission(context, uri, write = false)
            inputFolderUri = uri
            inputFolderName = DocumentFile.fromTreeUri(context, uri)?.name ?: "Selected folder"
            status = "Input folder selected."
        }
    }
    val selectNupFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: SecurityException) { }
            nupFileUri = uri
            nupFileName = DocumentFile.fromSingleUri(context, uri)?.name ?: "Selected NUP"
            status = "NUP selected for full extraction. Choose its destination and tap Extract NUP."
        }
    }
    val selectExplorerNup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: SecurityException) { }
            startExplorer(uri)
        }
    }
    val selectExtractFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistTreePermission(context, uri, write = true)
            extractFolderUri = uri
            extractFolderName = DocumentFile.fromTreeUri(context, uri)?.name ?: "Selected folder"
            status = "Extraction destination selected."
        }
    }
    val selectExplorerFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistTreePermission(context, uri, write = true)
            explorerFolderUri = uri
            explorerFolderName = DocumentFile.fromTreeUri(context, uri)?.name ?: "Selected folder"
            status = "Explorer output folder selected. Extraction starts only when you tap Extract selected files."
        }
    }
    val createNupFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val folderUri = inputFolderUri
        if (uri != null && folderUri != null) {
            scope.launch {
                isWorking = true
                progress = 0f
                progressText = "Preparing package..."
                status = "Packing started. Keep the app open."
                try {
                    val result = withContext(Dispatchers.IO) {
                        val inputDir = DocumentFile.fromTreeUri(context, folderUri)
                            ?: throw IllegalArgumentException("Cannot open the selected source folder")
                        val temp = File(context.cacheDir, "nup-pack-${UUID.randomUUID()}.nup")
                        var lastUiUpdateAt = 0L
                        var lastUiUpdateFile = 0
                        try {
                            NupPacker().pack(context, inputDir, temp) { current, total, fileName ->
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (current == total || current - lastUiUpdateFile >= 128 || now - lastUiUpdateAt >= 250L) {
                                    lastUiUpdateAt = now
                                    lastUiUpdateFile = current
                                    val fraction = if (total > 0) current.toFloat() / total else 0f
                                    scope.launch(Dispatchers.Main) {
                                        progress = fraction
                                        progressText = "Packing ($current / $total): $fileName"
                                    }
                                }
                            }
                            context.contentResolver.openOutputStream(uri, "w")?.buffered()?.use { output ->
                                temp.inputStream().buffered().use { input -> input.copyTo(output, 128 * 1024) }
                            } ?: throw IllegalStateException("Cannot write the selected NUP output file")
                            temp.length()
                        } finally {
                            temp.delete()
                        }
                    }
                    status = "NUP created successfully (${formatBytes(result)})."
                    Toast.makeText(context, "NUP created successfully", Toast.LENGTH_LONG).show()
                } catch (error: Throwable) {
                    Log.e("NupPacker", "Packing failed", error)
                    status = "Pack failed: ${error.localizedMessage ?: error.message ?: "Unknown error"}"
                    Toast.makeText(context, "Pack failed: ${error.message}", Toast.LENGTH_LONG).show()
                } finally {
                    isWorking = false
                    progressText = ""
                }
            }
        }
    }

    Scaffold(
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF171D33)) {
                NavigationBarItem(selected = activePage == 0, onClick = { activePage = 0 },
                    icon = { Text("⌂", fontSize = 20.sp) }, label = { Text("Home") })
                NavigationBarItem(selected = activePage == 1, onClick = { activePage = 1 },
                    icon = { Text("▤", fontSize = 20.sp) }, label = { Text("Explorer") })
            }
        },
        containerColor = Color(0xFF101426)
    ) { contentPadding ->
    Box(
        modifier = Modifier.fillMaxSize().padding(contentPadding)
            .background(Brush.verticalGradient(listOf(Color(0xFF101426), Color(0xFF1D2340))))
    ) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (activePage == 0) {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF252D55)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 22.dp, vertical = 24.dp)) {
                    Text("NUP MANAGER", fontSize = 12.sp, letterSpacing = 2.sp,
                        fontWeight = FontWeight.Bold, color = Color(0xFFA9B4FF))
                    Spacer(Modifier.height(7.dp))
                    Text("Package. Extract. Done.", fontSize = 28.sp,
                        fontWeight = FontWeight.Bold, color = Color.White)
                    Spacer(Modifier.height(6.dp))
                    Text("A clean and reliable workspace for your NUP containers.",
                        fontSize = 14.sp, color = Color(0xFFD1D7F5))
                }
            }

            SectionCard(title = "CREATE NUP", subtitle = "Pack a selected game folder into a compatible .nup file") {
                OutlinedButton(
                    onClick = { if (!isWorking) selectPackFolder.launch(null) },
                    enabled = !isWorking,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)
                ) { Text(inputFolderName?.let { "Source: $it" } ?: "Choose source folder", maxLines = 1) }
                Spacer(Modifier.height(9.dp))
                Button(
                    onClick = {
                        val folderName = inputFolderName.orEmpty().substringBeforeLast('.', inputFolderName.orEmpty())
                            .replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "game_dump" }
                        createNupFile.launch("$folderName.nup")
                    },
                    enabled = inputFolderUri != null && !isWorking,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF39D39F))
                ) { Text("Create NUP file", color = Color(0xFF09251D), fontWeight = FontWeight.Bold) }
            }

            SectionCard(title = "EXTRACT NUP", subtitle = "Open a NUP file and restore its contents to a folder") {
                OutlinedButton(
                    onClick = { if (!isWorking && !extractionIsRunning) selectNupFile.launch(arrayOf("*/*")) },
                    enabled = !isWorking && !extractionIsRunning,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)
                ) { Text(nupFileName?.let { "NUP file: $it" } ?: "Choose .nup file", maxLines = 1) }
                Spacer(Modifier.height(9.dp))
                OutlinedButton(
                    onClick = { if (!isWorking && !extractionIsRunning) selectExtractFolder.launch(null) },
                    enabled = !isWorking && !extractionIsRunning,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)
                ) { Text(extractFolderName?.let { "Destination: $it" } ?: "Choose destination folder", maxLines = 1) }
                Spacer(Modifier.height(9.dp))
                Button(
                    onClick = {
                        val archiveUri = nupFileUri ?: return@Button
                        val destinationUri = extractFolderUri ?: return@Button
                        try {
                            val record = ExtractionJobStore.newJob(
                                context,
                                archiveUri,
                                destinationUri,
                                nupFileName ?: "package.nup"
                            )
                            extractionJob = record
                            progress = 0f
                            val needsPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            if (needsPermission) {
                                pendingNotificationJob = record
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                ExtractionJobStore.enqueue(context, record)
                                status = "Extraction queued as a background task. Progress appears in the notification shade under NUP extraction."
                            }
                        } catch (error: Throwable) {
                            Log.e("NupExtractor", "Could not schedule extraction", error)
                            status = "Could not start extraction: ${error.localizedMessage ?: error.message ?: "Unknown error"}"
                        }
                    },
                    enabled = nupFileUri != null && extractFolderUri != null && !isWorking && !isCheckingExtractionWork && !extractionIsRunning,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8490FF))
                ) { Text(if (extractionIsRunning) "Extracting in background..." else "Extract NUP", color = Color.White, fontWeight = FontWeight.Bold) }
                if (extractionJob != null) {
                    val currentJob = extractionJob!!
                    val workState = extractionWorkInfo?.state
                    if (workState == null || workState == WorkInfo.State.FAILED || workState == WorkInfo.State.CANCELLED) {
                        OutlinedButton(
                            onClick = {
                                ExtractionJobStore.enqueue(context, currentJob, replace = true)
                                status = "Resuming from the last completed file in ${currentJob.outputFolderName}."
                            },
                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)
                        ) { Text("Resume from last checkpoint") }
                    }
                    OutlinedButton(
                        onClick = {
                            extractionLog = readLogTail(ExtractionJobStore.logFile(context, currentJob.id))
                            showExtractionLog = !showExtractionLog
                        },
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)
                    ) { Text(if (showExtractionLog) "Hide extraction log" else "View extraction log") }
                    if (showExtractionLog) {
                        Text(
                            extractionLog.ifBlank { "The extraction log will appear when the background worker starts." },
                            color = Color(0xFFB9C1DD), fontSize = 11.sp
                        )
                    }
                    Text("Output folder: ${currentJob.outputFolderName} · progress and checkpoints are saved between app sessions.",
                        color = Color(0xFFAEB7D5), fontSize = 11.sp)
                    Text("The progress notification is silent and appears in the notification shade. If notifications are denied or the channel is disabled, the task remains visible in Android Task Manager.",
                        color = Color(0xFFAEB7D5), fontSize = 11.sp)
                    TextButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                    }) { Text("Open notification settings") }
                }
            }
            }

            if (activePage == 1) {
            SectionCard(title = "NUP FILE EXPLORER", subtitle = "Browse files inside NUP and SARC.ZS archives, then extract any selection to your chosen destination folder") {
                OutlinedButton(onClick = { if (!isWorking) selectExplorerNup.launch(arrayOf("*/*")) }, enabled = !isWorking,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)) {
                    Text(explorerNupName?.let { "Explorer NUP: $it" } ?: "Choose NUP file to explore", maxLines = 1)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { if (!isWorking) selectExplorerFolder.launch(null) }, enabled = !isWorking,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)) {
                    Text(explorerFolderName?.let { "Selected-file output: $it" } ?: "Choose selected-file output folder", maxLines = 1)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        explorerNupUri?.let(::startExplorer)
                    },
                    enabled = explorerNupUri != null && !isWorking,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp)
                ) { Text(if (layoutEntries.isEmpty()) "Open / rescan NUP index" else "Rescan NUP index (${layoutEntries.size})") }
                if (layoutEntries.isEmpty() && !isWorking) {
                    Text(if (explorerNupUri == null) "Choose a NUP file above. Its index opens automatically; SARC contents stay unopened until you tap Browse."
                        else "No files are indexed. Use Rescan, or choose a different NUP file.", color = Color(0xFFFFD180), fontSize = 13.sp)
                }
                if (layoutEntries.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    SectionCard(title = "ROMFS FOLDERS", subtitle = "Browse folders under romfs, select one, then save its contents as a ZIP file") {
                        val currentFolders = romfsFolders.filter { folder ->
                            if (romfsCurrentPath.equals("romfs", ignoreCase = true)) folder.parentPath.equals("romfs", ignoreCase = true)
                            else folder.parentPath == romfsCurrentPath
                        }
                        val selectedFolderInfo = romfsFolders.firstOrNull { it.path == selectedRomfsFolder }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                enabled = !isWorking && romfsCurrentPath.contains('/'),
                                onClick = { romfsCurrentPath = romfsCurrentPath.substringBeforeLast('/') }
                            ) { Text("Up") }
                            Text(romfsCurrentPath, color = Color(0xFFD1D7F5), fontSize = 12.sp)
                        }
                        if (currentFolders.isEmpty()) {
                            Text("No subfolders found here. Expand a SARC archive with Browse in the file list below if its contents are needed.",
                                color = Color(0xFFFFD180), fontSize = 12.sp)
                        } else {
                            LazyColumn(
                                Modifier.fillMaxWidth().heightIn(max = 280.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(currentFolders) { folder ->
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFF252D55)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            RadioButton(
                                                selected = selectedRomfsFolder == folder.path,
                                                enabled = !isWorking,
                                                onClick = { selectedRomfsFolder = folder.path }
                                            )
                                            Column(Modifier.weight(1f)) {
                                                Text(folder.name, color = Color.White, fontSize = 13.sp)
                                                Text("${folder.fileCount} files · ${formatBytes(folder.sizeBytes)}", color = Color(0xFFB9C1DD), fontSize = 11.sp)
                                            }
                                            TextButton(enabled = !isWorking, onClick = { romfsCurrentPath = folder.path }) {
                                                Text("Open")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Button(
                            enabled = selectedFolderInfo != null && !isWorking,
                            onClick = {
                                val folder = selectedFolderInfo ?: return@Button
                                val safeName = folder.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "romfs_folder" }
                                createRomfsZip.launch("$safeName.zip")
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(13.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF39D39F))
                        ) {
                            Text(
                                selectedFolderInfo?.let { "Save ${it.name} as ZIP" } ?: "Select a ROMFS folder",
                                color = Color(0xFF09251D), fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    OutlinedTextField(value = layoutQuery, onValueChange = { layoutQuery = it }, label = { Text("Search path, folder, or filename (e.g. romfs/Layout)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    val matches = layoutMatches
                    val shown = matches.take(500)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${matches.size} files • ${selectedLayoutPaths.size} selected", color = Color(0xFFD1D7F5), fontSize = 12.sp, modifier = Modifier.weight(1f).align(Alignment.CenterVertically))
                        TextButton(enabled = !isWorking, onClick = {
                            val currentSelection = selectedLayoutPaths
                            scope.launch {
                                selectedLayoutPaths = withContext(Dispatchers.Default) {
                                    currentSelection + matches.map { it.path }
                                }
                            }
                        }) { Text("Select matches") }
                        TextButton(enabled = !isWorking, onClick = { selectedLayoutPaths = emptySet() }) { Text("Clear") }
                    }
                    if (matches.size > shown.size) Text("Showing first 500 matches. Narrow the search to select a specific folder or file set.", color = Color(0xFFFFD180), fontSize = 11.sp)
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(shown) { entry ->
                            val checked = selectedLayoutPaths.contains(entry.path)
                            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF252D55)), modifier = Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = checked, enabled = !isWorking, onCheckedChange = { on -> selectedLayoutPaths = if (on) selectedLayoutPaths + entry.path else selectedLayoutPaths - entry.path })
                                    Column(Modifier.weight(1f)) {
                                        Text(entry.path, color = Color.White, fontSize = 12.sp)
                                        Text("${entry.type} • ${formatBytes(entry.size)} • ${if (entry.name.endsWith(".sarc.zs", true)) "compressed SARC archive" else if (entry.priority == 0) "dialog/text priority" else "file"}", color = Color(0xFFB9C1DD), fontSize = 11.sp)
                                    }
                                    if (entry.isArchive) TextButton(enabled = !isWorking, onClick = {
                                        val session = layoutSession ?: return@TextButton
                                        isWorking = true
                                        progressText = "Opening ${entry.name}…"
                                        scope.launch {
                                            try {
                                                val currentSelection = selectedLayoutPaths
                                                val expandedResult = withContext(Dispatchers.IO) {
                                                    val expanded = session.expandArchive(entry)
                                                    Triple(
                                                        expanded,
                                                        session.files(),
                                                        currentSelection + expanded.filter { it.type != "Other" }.map { it.path }
                                                    )
                                                }
                                                val children = expandedResult.first
                                                layoutEntries = expandedResult.second
                                                selectedLayoutPaths = expandedResult.third
                                                status = "Browsed ${entry.name}: ${children.size} files found. Select any files to extract."
                                            } catch (error: Throwable) {
                                                status = "Cannot browse ${entry.name}: ${error.localizedMessage ?: error.message ?: "Invalid archive"}"
                                            } finally {
                                                isWorking = false
                                                progressText = ""
                                            }
                                        }
                                    }) { Text("Browse") }
                                    if (entry.type != "Other") TextButton(onClick = { scope.launch { preview = withContext(Dispatchers.IO) { LayoutAnalyzers.analyze(entry.type, layoutSession!!.read(entry)) } } }) { Text("Preview") }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        val session = layoutSession
                        val destination = explorerFolderUri
                        if (session == null) return@Button
                        if (destination == null) {
                            status = "Choose an output folder in the Explorer section first."
                        } else {
                            isWorking = true
                            progress = 0f
                            progressText = "Preparing selected-file extraction…"
                            scope.launch {
                                var lastProgressAt = 0L
                                var lastProgressFile = 0
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        extractSelectedFiles(context, session, layoutEntries.filter { selectedLayoutPaths.contains(it.path) }, destination) { current, total, path ->
                                            val now = android.os.SystemClock.elapsedRealtime()
                                            if (current == total || current - lastProgressFile >= 128 || now - lastProgressAt >= 250L) {
                                                lastProgressAt = now
                                                lastProgressFile = current
                                                val fraction = if (total > 0) current.toFloat() / total else 0f
                                                scope.launch(Dispatchers.Main) {
                                                    progress = fraction
                                                    progressText = "Extracting selection ($current / $total): $path"
                                                }
                                            }
                                        }
                                    }
                                    status = "Extracted ${result.second} selected files to ${result.first}."
                                    Toast.makeText(context, "Selected files extracted", Toast.LENGTH_LONG).show()
                                } catch (error: Throwable) {
                                    status = "Selected extraction failed: ${error.localizedMessage ?: error.message ?: "Unknown error"}"
                                } finally { isWorking = false; progressText = "" }
                            }
                        }
                    }, enabled = selectedLayoutPaths.isNotEmpty() && !isWorking, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(13.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF39D39F))) { Text("Extract selected files / folder contents", color = Color(0xFF09251D), fontWeight = FontWeight.Bold) }
                }
            }
            preview?.let { result ->
                SectionCard(title = "READ-ONLY PREVIEW · ${result.type}", subtitle = result.summary) {
                    result.sections.take(40).forEach { Text(it, color = Color(0xFFB9C1DD), fontSize = 11.sp) }
                    result.panes.forEach { pane -> Text("${pane.kind} ${pane.name} — pos ${pane.x},${pane.y}; size ${pane.width}×${pane.height}; alignment ${pane.alignment ?: "Unknown"}", color = Color.White, fontSize = 12.sp) }
                    result.animationTargets.forEach { Text("Animation target: $it", color = Color.White, fontSize = 12.sp) }
                    result.messages.take(20).forEach { Text("${it.first}: ${it.second}", color = Color.White, fontSize = 12.sp) }
                }
            }
            }

            if (isWorking || extractionIsRunning) {
                Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF252D55)), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(if (extractionIsRunning) "EXTRACTION RUNNING IN BACKGROUND" else "WORKING", fontSize = 11.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold, color = Color(0xFFA9B4FF))
                        Spacer(Modifier.height(9.dp))
                        LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth(), color = Color(0xFF39D39F), trackColor = Color(0xFF3A426A))
                        Spacer(Modifier.height(8.dp))
                        Text(progressText, fontSize = 12.sp, color = Color(0xFFD1D7F5), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                    }
                }
            } else if (status.isNotEmpty()) {
                Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF202842)), modifier = Modifier.fillMaxWidth()) {
                    Text(status, fontSize = 13.sp, color = Color(0xFFD1D7F5), modifier = Modifier.padding(16.dp), textAlign = TextAlign.Center)
                }
            }
            Text("Uses Android's system picker. No broad storage permission is required.", fontSize = 11.sp,
                color = Color(0xFFAEB7D5), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp))
        }
    }
    }
}

@Composable
private fun SectionCard(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1C2340)), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp)) {
            Text(title, fontSize = 12.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold, color = Color(0xFFB7C0FF))
            Spacer(Modifier.height(5.dp))
            Text(subtitle, fontSize = 13.sp, color = Color(0xFFB9C1DD))
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}

private fun persistTreePermission(context: android.content.Context, uri: Uri, write: Boolean) {
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
    try { context.contentResolver.takePersistableUriPermission(uri, flags) }
    catch (_: SecurityException) { }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024f)
    else -> "%.1f MB".format(bytes / (1024f * 1024f))
}

private fun readLogTail(file: File, maxBytes: Int = 12_000): String {
    if (!file.exists() || file.length() == 0L) return ""
    return try {
        java.io.RandomAccessFile(file, "r").use { input ->
            val start = (input.length() - maxBytes).coerceAtLeast(0L)
            input.seek(start)
            val bytes = ByteArray((input.length() - start).toInt())
            input.readFully(bytes)
            var text = String(bytes, Charsets.UTF_8)
            if (start > 0L) text = text.substringAfter('\n', "")
            text
        }
    } catch (_: Exception) { "Could not read the log file." }
}
