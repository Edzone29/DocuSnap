package com.edzone.docusnap

import android.app.Activity
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edzone.docusnap.data.DocFormat
import com.edzone.docusnap.data.ScanDocument
import com.edzone.docusnap.data.ScannedPage
import com.edzone.docusnap.ui.DocuSnapTheme
import com.edzone.docusnap.ui.MainViewModel
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DocuSnapTheme(darkMode = vm.settings.darkMode) {
                DocuSnapApp(vm = vm, activity = this)
            }
        }
    }
}

private enum class AppTab(val label: String) {
    SCAN("Scan"),
    CONVERT("Convert"),
    HISTORY("History"),
    SETTINGS("Settings")
}

private val CONVERT_MIME_TYPES = arrayOf(
    "image/*",
    "application/pdf",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DocuSnapApp(vm: MainViewModel, activity: Activity) {
    var activeTab by remember { mutableStateOf(AppTab.SCAN) }
    val snackbarHostState = remember { SnackbarHostState() }

    // Camera scanner fallback picker (Scan tab)
    val scanFallbackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) vm.scanUris(uris, appendToActive = vm.activeDoc != null)
    }

    // Dedicated Convert tab picker (accepts JPG/PNG, PDF, DOCX, XLSX)
    val convertFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) vm.loadConvertUris(uris)
    }

    // ML Kit Document Scanner (auto corner crop, perspective flatten, shadow cleanup)
    var appendOnScan by remember { mutableStateOf(false) }
    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val uris = scanResult?.pages?.map { it.imageUri } ?: emptyList()
            if (uris.isNotEmpty()) vm.scanUris(uris, appendToActive = appendOnScan)
        }
    }

    fun launchDocumentScanner(append: Boolean) {
        appendOnScan = append
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(20)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener {
                scanFallbackPicker.launch(arrayOf("image/*"))
            }
    }

    val msg = vm.statusMessage
    LaunchedEffect(msg) {
        if (!msg.isNullOrBlank()) {
            val hasOpen = msg.startsWith("Saved to Downloads/")
            val res = snackbarHostState.showSnackbar(
                message = msg,
                actionLabel = if (hasOpen) "Open" else null,
                duration = SnackbarDuration.Short
            )
            if (res == SnackbarResult.ActionPerformed && hasOpen) vm.openLastSaved()
            vm.clearMessage()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("DocuSnap", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(
                            "${activeTab.label} · ${vm.settings.watermarkText.ifBlank { "edzone" }}",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { vm.updateSettings { it.copy(darkMode = !it.darkMode) } }) {
                        Icon(
                            if (vm.settings.darkMode) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
                            contentDescription = "Switch theme"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = activeTab == AppTab.SCAN,
                    onClick = { activeTab = AppTab.SCAN },
                    icon = { Icon(Icons.Outlined.DocumentScanner, contentDescription = "Scan") },
                    label = { Text(AppTab.SCAN.label) }
                )
                NavigationBarItem(
                    selected = activeTab == AppTab.CONVERT,
                    onClick = { activeTab = AppTab.CONVERT },
                    icon = { Icon(Icons.Outlined.SwapHoriz, contentDescription = "Convert") },
                    label = { Text(AppTab.CONVERT.label) }
                )
                NavigationBarItem(
                    selected = activeTab == AppTab.HISTORY,
                    onClick = { activeTab = AppTab.HISTORY },
                    icon = { Icon(Icons.Outlined.History, contentDescription = "History") },
                    label = { Text(AppTab.HISTORY.label) }
                )
                NavigationBarItem(
                    selected = activeTab == AppTab.SETTINGS,
                    onClick = { activeTab = AppTab.SETTINGS },
                    icon = { Icon(Icons.Outlined.Settings, contentDescription = "Settings") },
                    label = { Text(AppTab.SETTINGS.label) }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            when (activeTab) {
                AppTab.SCAN -> ScanScreen(
                    vm = vm,
                    onScan = { launchDocumentScanner(append = false) },
                    onAddPages = { launchDocumentScanner(append = true) },
                    onSendToConvert = { doc ->
                        vm.openDocInConvert(doc)
                        activeTab = AppTab.CONVERT
                    }
                )
                AppTab.CONVERT -> ConvertScreen(
                    vm = vm,
                    onPickFiles = { convertFilePicker.launch(CONVERT_MIME_TYPES) }
                )
                AppTab.HISTORY -> HistoryScreen(
                    vm = vm,
                    onOpenConvert = { doc ->
                        vm.openDocInConvert(doc)
                        activeTab = AppTab.CONVERT
                    }
                )
                AppTab.SETTINGS -> SettingsScreen(vm = vm)
            }
        }
    }
}

/* ==================== PAGE 1: SCAN (CAMERA ONLY) ==================== */
@Composable
private fun ScanScreen(
    vm: MainViewModel,
    onScan: () -> Unit,
    onAddPages: () -> Unit,
    onSendToConvert: (ScanDocument) -> Unit
) {
    val doc = vm.activeDoc
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Camera document scanner", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Auto-crops corners, flattens tilted paper, removes shadows, and reads text offline with logos and signatures.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onScan,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Outlined.DocumentScanner, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (doc == null) "Start scanning" else "Scan new document")
                    }
                    if (vm.isScanning) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        if (doc != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "${doc.docType} · ${doc.pages.size} page(s)",
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { vm.clearActiveDoc() }) { Text("Clear") }
                        }
                        OutlinedTextField(
                            value = doc.title,
                            onValueChange = { vm.updateActiveTitle(it) },
                            label = { Text("Document name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = onAddPages,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Add page")
                            }
                            OutlinedButton(
                                onClick = { vm.printDoc(doc) },
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Outlined.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Print")
                            }
                        }
                        Button(
                            onClick = { onSendToConvert(doc) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Outlined.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Choose format & convert")
                        }
                    }
                }
            }

            itemsIndexed(doc.pages, key = { _, p -> p.id }) { idx, page ->
                PageVerifyCard(
                    index = idx,
                    total = doc.pages.size,
                    page = page,
                    onMoveUp = { vm.movePage(idx, -1) },
                    onMoveDown = { vm.movePage(idx, 1) },
                    onDelete = { vm.removePage(page.id) },
                    onToggleLogos = { vm.updatePageToggle(page.id, useLogos = !page.useLogos) },
                    onToggleSigs = { vm.updatePageToggle(page.id, useSignatures = !page.useSignatures) },
                    onToggleTable = { vm.updatePageToggle(page.id, forceTable = !page.forceTable) },
                    onSaveLetterhead = { vm.saveLetterheadFromPage(page) },
                    onTextChanged = { vm.updatePageText(page.id, it) }
                )
            }
        }

        item { WatermarkFooter(vm.settings.watermarkText) }
    }
}

/* ==================== PAGE 2: CONVERT (SEPARATE FILE CONVERTER) ==================== */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConvertScreen(
    vm: MainViewModel,
    onPickFiles: () -> Unit
) {
    val queue = vm.convertDocs
    var dropdownExpanded by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Step 1: Upload File(s)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("1. Upload file(s)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Supports Photos (JPG/PNG), PDF, Word (.docx), and Excel (.xlsx). Pick one or multiple files to batch convert.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onPickFiles,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (queue.isEmpty()) "Choose file(s)" else "Choose different file(s)")
                    }
                    if (vm.isConverting) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // Loaded File Preview Cards
        if (queue.isNotEmpty()) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp)
                ) {
                    Text("${queue.size} file(s) ready", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                    TextButton(onClick = { vm.clearConvertQueue() }) { Text("Clear") }
                }
            }

            items(queue, key = { it.id }) { doc ->
                val snippet = doc.pages.firstOrNull()?.rawText?.trim()?.replace("\n", " ")?.take(140) ?: ""
                val rowsCount = doc.pages.sumOf { it.tableRows.size }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(doc.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${doc.docType} · ${doc.pages.size} page(s) · $rowsCount line/row(s)",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (queue.size > 1) {
                                IconButton(onClick = { vm.removeConvertDoc(doc.id) }) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Remove")
                                }
                            }
                        }
                        if (snippet.isNotBlank()) {
                            Text(
                                snippet,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Step 2: Output Format Dropdown + Step 3: Convert
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("2. Choose output format", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                        ExposedDropdownMenuBox(
                            expanded = dropdownExpanded,
                            onExpandedChange = { dropdownExpanded = !dropdownExpanded }
                        ) {
                            OutlinedTextField(
                                value = "${vm.convertTargetFormat.label} (.${vm.convertTargetFormat.ext})",
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("Convert to") },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                                modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth()
                            )
                            ExposedDropdownMenu(
                                expanded = dropdownExpanded,
                                onDismissRequest = { dropdownExpanded = false }
                            ) {
                                DocFormat.entries.forEach { fmt ->
                                    DropdownMenuItem(
                                        text = { Text("${fmt.label} (.${fmt.ext})") },
                                        onClick = {
                                            vm.convertTargetFormat = fmt
                                            dropdownExpanded = false
                                        }
                                    )
                                }
                            }
                        }

                        Text("3. Convert & save", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Button(
                            onClick = { vm.runBatchConvert(vm.convertTargetFormat) },
                            enabled = !vm.isConverting,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                if (queue.size > 1) "Convert all (${queue.size}) to ${vm.convertTargetFormat.label}"
                                else "Convert to ${vm.convertTargetFormat.label}"
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { vm.batchShareDocs(queue, vm.convertTargetFormat) },
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Share")
                            }
                            if (queue.size == 1) {
                                OutlinedButton(
                                    onClick = { vm.printDoc(queue.first()) },
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Outlined.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Print")
                                }
                            }
                        }
                    }
                }
            }
        }

        item { WatermarkFooter(vm.settings.watermarkText) }
    }
}

@Composable
private fun WatermarkFooter(text: String) {
    Text(
        "${text.ifBlank { "edzone" }} · DocuSnap",
        fontSize = 11.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        textAlign = TextAlign.Center
    )
}

@Composable
private fun PageVerifyCard(
    index: Int,
    total: Int,
    page: ScannedPage,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onToggleLogos: () -> Unit,
    onToggleSigs: () -> Unit,
    onToggleTable: () -> Unit,
    onSaveLetterhead: () -> Unit,
    onTextChanged: (String) -> Unit
) {
    var showOriginal by remember { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Page ${index + 1} of $total", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (index > 0) IconButton(onClick = onMoveUp) { Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move up") }
                if (index < total - 1) IconButton(onClick = onMoveDown) { Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move down") }
                IconButton(onClick = onDelete) { Icon(Icons.Outlined.Delete, contentDescription = "Remove page", tint = MaterialTheme.colorScheme.error) }
            }

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = showOriginal,
                        onClick = { showOriginal = !showOriginal },
                        label = { Text(if (showOriginal) "Showing photo" else "Show photo") }
                    )
                }
                item { FilterChip(selected = page.useLogos, onClick = onToggleLogos, label = { Text("Logos") }) }
                item { FilterChip(selected = page.useSignatures, onClick = onToggleSigs, label = { Text("Signatures") }) }
                item { FilterChip(selected = page.forceTable, onClick = onToggleTable, label = { Text("Force table") }) }
                if (page.leftLogoPath != null || page.rightLogoPath != null) {
                    item { AssistChip(onClick = onSaveLetterhead, label = { Text("Save letterhead") }) }
                }
            }

            if (showOriginal && page.imagePath.isNotBlank()) {
                val bmp = remember(page.imagePath) {
                    runCatching { BitmapFactory.decodeFile(File(page.imagePath).absolutePath) }.getOrNull()
                }
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Original scanned page",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    )
                }
            } else {
                OutlinedTextField(
                    value = page.rawText,
                    onValueChange = onTextChanged,
                    label = { Text("Extracted text (${page.detectedFormat.label})") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp)
                )
            }
        }
    }
}

@Composable
private fun HistoryScreen(vm: MainViewModel, onOpenConvert: (ScanDocument) -> Unit) {
    var query by remember { mutableStateOf("") }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }

    val filtered = vm.history.filter { d ->
        query.isBlank() ||
            d.title.contains(query, ignoreCase = true) ||
            d.docType.contains(query, ignoreCase = true) ||
            d.pages.any { it.rawText.contains(query, ignoreCase = true) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search title, type, or text") },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (selectedIds.isNotEmpty()) {
            val chosen = vm.history.filter { it.id in selectedIds }
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("${chosen.size} selected", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { vm.batchExportDocs(chosen, DocFormat.PDF) }) { Text("PDF") }
                    TextButton(onClick = { vm.batchExportDocs(chosen, DocFormat.DOCX) }) { Text("Word") }
                    TextButton(onClick = { vm.batchShareDocs(chosen, DocFormat.PDF) }) { Text("Share") }
                    IconButton(onClick = { selectedIds = emptySet() }) { Icon(Icons.Outlined.Close, contentDescription = "Clear") }
                }
            }
        }

        if (filtered.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No saved documents yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(filtered, key = { it.id }) { doc ->
                    val checked = doc.id in selectedIds
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                            .clickable { onOpenConvert(doc) }
                    ) {
                        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { isChecked ->
                                    selectedIds = if (isChecked) selectedIds + doc.id else selectedIds - doc.id
                                }
                            )
                            Column(modifier = Modifier.weight(1f).padding(horizontal = 6.dp)) {
                                Text(doc.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${doc.docType} · ${doc.pages.size} page(s) · ${doc.date}",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { vm.printDoc(doc) }) {
                                Icon(Icons.Outlined.Print, contentDescription = "Print")
                            }
                            IconButton(onClick = { vm.deleteDoc(doc.id) }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Delete", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(vm: MainViewModel) {
    val s = vm.settings
    var wmText by remember(s.watermarkText) { mutableStateOf(s.watermarkText) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Watermark", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Add watermark to exports", modifier = Modifier.weight(1f))
                        Switch(checked = s.showWatermark, onCheckedChange = { vm.updateSettings { cur -> cur.copy(showWatermark = it) } })
                    }
                    OutlinedTextField(
                        value = wmText,
                        onValueChange = { wmText = it },
                        label = { Text("Watermark text") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { vm.updateSettings { it.copy(watermarkText = wmText.ifBlank { "edzone" }) } },
                        modifier = Modifier.heightIn(min = 44.dp)
                    ) { Text("Save watermark") }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Reusable letterhead", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (s.savedLetterheadLines.isNotEmpty() || s.savedLeftLogoPath != null || s.savedRightLogoPath != null)
                            "Saved letterhead ready (${s.savedLetterheadLines.size} lines)."
                        else
                            "Scan a document with logos and tap \"Save letterhead\" on its page card.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Apply saved letterhead to new exports", modifier = Modifier.weight(1f))
                        Switch(checked = s.useSavedLetterhead, onCheckedChange = { vm.updateSettings { cur -> cur.copy(useSavedLetterhead = it) } })
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Storage", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Text("${vm.history.size} saved document(s) stored offline on this device.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(
                        onClick = { vm.clearAllHistory() },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.heightIn(min = 44.dp)
                    ) { Text("Clear all history") }
                }
            }
        }
    }
}
