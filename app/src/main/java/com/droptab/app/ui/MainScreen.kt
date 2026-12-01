package com.droptab.app.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape

import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droptab.app.DropTabApp
import com.droptab.app.billing.ProEntitlementState
import com.droptab.app.service.DropTabService
import com.droptab.app.service.ServiceState
import com.droptab.app.service.SharedContentState
import com.droptab.app.session.SessionEvent
import com.droptab.app.session.SharedFileEntry
import com.droptab.app.session.TextMessageSource
import com.droptab.app.storage.TransferDirection
import com.droptab.app.storage.SelectedFolderScanner
import com.droptab.app.storage.TextHistoryEntry
import com.droptab.app.storage.TextHistorySnapshot
import com.droptab.app.storage.TransferProgress
import com.droptab.app.storage.TransferStatus
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val NumericStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
)

private data class IncomingText(val sessionId: String, val device: String, val text: String)

@Composable
fun MainScreen(onStartServer: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as DropTabApp
    val billingManager = app.billingManager
    val entitlement by billingManager.entitlementState.collectAsState()
    val billingMessage by billingManager.message.collectAsState()
    val productPrice by billingManager.productPrice.collectAsState()
    val textHistoryStore = remember(app) { app.textHistoryStore }
    val historySnapshot by textHistoryStore.snapshots.collectAsState(initial = TextHistorySnapshot())
    val scope = rememberCoroutineScope()
    val serviceState by DropTabService.state.collectAsState()
    val sessions by DropTabService.activeSessions.collectAsState()
    val pendingRequests by DropTabService.pendingApprovals.collectAsState()
    val sharedFiles by DropTabService.sharedFiles.collectAsState()
    val sharedContent by DropTabService.sharedContent.collectAsState()
    val uiError by DropTabService.uiError.collectAsState()
    var helpVisible by remember { mutableStateOf(false) }
    var outgoingText by remember { mutableStateOf("") }
    var clipboardFeedback by remember { mutableStateOf(false) }
    val activeTexts = remember { mutableStateListOf<IncomingText>() }
    val currentIsPro by rememberUpdatedState(entitlement == ProEntitlementState.Pro)
    val currentHistoryEnabled by rememberUpdatedState(historySnapshot.enabled)
    val transferErrorsDismissed = remember { mutableStateListOf<String>() }
    var hiddenServiceError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(serviceState) {
        if (serviceState !is ServiceState.Error) hiddenServiceError = null
    }

    LaunchedEffect(Unit) {
        DropTabService.sessionEvents.collect { event ->
            when (event) {
                is SessionEvent.TextShared -> {
                    val device = when (event.source) {
                        TextMessageSource.BROWSER -> sessions.firstOrNull { it.sessionId == event.sessionId }?.clientLabel ?: "Bağlı PC"
                        TextMessageSource.PHONE -> "Telefondan gönderildi"
                    }
                    activeTexts.clear()
                    activeTexts.add(IncomingText(event.sessionId, device, event.text))
                    if (currentIsPro && currentHistoryEnabled) {
                        textHistoryStore.record(device, event.text)
                    }
                }
                is SessionEvent.SessionRevoked -> Unit
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 30),
    ) { uris -> onPickedUris(context, uris) }
    val documentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> onPickedUris(context, uris) }
    var scanningFolder by remember { mutableStateOf(false) }
    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null && entitlement == ProEntitlementState.Pro) {
            scope.launch {
                scanningFolder = true
                try {
                    val files = withContext(Dispatchers.IO) {
                        context.contentResolver.takePersistableUriPermission(
                            treeUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                        SelectedFolderScanner.scan(context, treeUri)
                    }
                    if (files.isEmpty()) {
                        DropTabService.reportUiError("Seçilen klasörde paylaşılabilir dosya bulunamadı.")
                    } else {
                        DropTabService.addSelectedFiles(context, files)
                        DropTabService.reportUiError("${files.size} klasör dosyası paylaşıma eklendi.")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    DropTabService.reportUiError("Klasör okunamadı. İzni kontrol edip klasörü yeniden seçin.")
                } finally {
                    scanningFolder = false
                }
            }
        } else if (treeUri != null) {
            DropTabService.reportUiError("Klasör aktarımı DropTab Pro özelliğidir.")
        }
    }

    if (helpVisible) {
        AlertDialog(
            onDismissRequest = { helpVisible = false },
            title = { Text("Bağlanamıyor musun?") },
            text = {
                Text(
                    "Telefon ve bilgisayar aynı yerel Wi‑Fi ağına bağlı olmalı. Ortak, misafir veya kurumsal Wi‑Fi ağlarında AP Isolation (istemci izolasyonu) cihazların birbirine erişmesini engelleyebilir. Ağ yöneticisine danışın veya güvendiğiniz başka bir yerel ağ deneyin. Bağlantı her ağda garanti edilemez.",
                )
            },
            confirmButton = { TextButton(onClick = { helpVisible = false }) { Text("Anladım") } },
        )
    }

    pendingRequests.firstOrNull()?.let { request ->
        AlertDialog(
            onDismissRequest = { DropTabService.rejectPair(context, request.requestId) },
            title = { Text("Bağlantı isteği") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${request.clientLabel} bu telefona bağlanmak istiyor.")
                    Text("Yalnızca tanıdığınız bir cihazsa onaylayın.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(onClick = { DropTabService.approvePair(context, request.requestId) }) { Text("Onayla") }
            },
            dismissButton = {
                OutlinedButton(onClick = { DropTabService.rejectPair(context, request.requestId) }) { Text("Reddet") }
            },
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Header(onHelp = { helpVisible = true })

            if (serviceState is ServiceState.Error && hiddenServiceError != (serviceState as ServiceState.Error).message) {
                ErrorBanner(
                    message = (serviceState as ServiceState.Error).message,
                    onDismiss = { hiddenServiceError = (serviceState as ServiceState.Error).message },
                )
            }
            if (uiError != null) {
                ErrorBanner(message = uiError.orEmpty(), onDismiss = DropTabService::dismissUiError)
            }
            if (sharedContent is SharedContentState.RequiresReselection) {
                ErrorBanner(
                    message = (sharedContent as SharedContentState.RequiresReselection).message,
                    onDismiss = DropTabService::clearSharedContent,
                )
            }

            ConnectionCard(
                serviceState = serviceState,
                onStart = onStartServer,
                onStop = { DropTabService.stop(context) },
                onRefreshPin = { DropTabService.generateNewPin(context) },
            )

            ProCard(
                entitlement = entitlement,
                price = productPrice,
                message = billingMessage,
                onPurchase = {
                    (context as? Activity)?.let(billingManager::launchProPurchase)
                        ?: DropTabService.reportUiError("Satın alma ekranı bu cihazda açılamadı.")
                },
                onRestore = billingManager::restorePurchases,
            )

            if (sharedContent is SharedContentState.Ready) {
                val content = (sharedContent as SharedContentState.Ready).content
                if (content.uris.isNotEmpty() || !content.text.isNullOrBlank()) {
                    SurfaceCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "Paylaş menüsünden ${content.uris.size} dosya/metin alındı${if (sessions.isEmpty()) "; bağlanınca gönderilecek" else ""}.",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = DropTabService::clearSharedContent) { Text("Kapat") }
                        }
                    }
                }
            }

            if (sessions.isNotEmpty()) {
                SectionTitle("Bağlı cihazlar", sessions.size)
                sessions.forEach { session ->
                    SessionCard(session.clientLabel) {
                        DropTabService.revokeSession(context, session.sessionId)
                    }
                }
            }

            SharingCard(
                sharedFiles = sharedFiles,
                hasRunningService = serviceState is ServiceState.Running,
                onPickPhotos = {
                    photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                },
                onPickDocuments = { documentPicker.launch(arrayOf("*/*")) },
                onPickFolder = {
                    if (entitlement == ProEntitlementState.Pro) folderPicker.launch(null)
                    else DropTabService.reportUiError("Klasör aktarımı DropTab Pro özelliğidir.")
                },
                isPro = entitlement == ProEntitlementState.Pro,
                scanningFolder = scanningFolder,
                onRemove = { file -> DropTabService.removeSelectedUri(context, file.fileId) },
            )

            TransferCard(
                serviceState = serviceState,
                dismissedErrors = transferErrorsDismissed,
                onCancel = { transferId -> DropTabService.cancelTransfer(context, transferId) },
            )

            TextBridgeCard(
                activeTexts = activeTexts,
                isPro = entitlement == ProEntitlementState.Pro,
                historySnapshot = historySnapshot,
                onHistoryToggle = { enabled -> scope.launch { textHistoryStore.setEnabled(enabled) } },
                onClearHistory = { scope.launch { textHistoryStore.clear() } },
                outgoingText = outgoingText,
                onOutgoingTextChange = { outgoingText = it },
                onSend = {
                    sessions.firstOrNull()?.let { session ->
                        DropTabService.sendText(context, session.sessionId, outgoingText.trim())
                        outgoingText = ""
                    }
                },
                canSend = sessions.isNotEmpty() && outgoingText.isNotBlank(),
                onCopy = { text ->
                    val manager = context.getSystemService(android.content.ClipboardManager::class.java)
                    manager?.setPrimaryClip(android.content.ClipData.newPlainText("DropTab", text))
                    clipboardFeedback = true
                },
                clipboardFeedback = clipboardFeedback,
                onFeedbackDismiss = { clipboardFeedback = false },
            )

            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun Header(onHelp: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("DropTab", style = MaterialTheme.typography.headlineMedium)
            TextButton(onClick = onHelp, modifier = Modifier.height(48.dp)) { Text("Bağlanamıyor musun?") }
        }
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            shape = RoundedCornerShape(50),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        ) {
            Text(
                "Güvenilir yerel Wi-Fi · HTTP",
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun ConnectionCard(
    serviceState: ServiceState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRefreshPin: () -> Unit,
) {
    SurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Bağlantı", style = MaterialTheme.typography.titleLarge)
                    Text(
                        when (serviceState) {
                            is ServiceState.Running -> "Sunucu çalışıyor · bilgisayarınızdan bağlanın"
                            is ServiceState.Error -> "Sunucu başlatılamadı"
                            ServiceState.Stopped -> "Dosyaları yerel ağda aktarın"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = if (serviceState is ServiceState.Running) onStop else onStart,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = if (serviceState is ServiceState.Running) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(if (serviceState is ServiceState.Running) "Sunucuyu Durdur" else "Sunucuyu Başlat")
            }
            if (serviceState is ServiceState.Running) {
                val url = "http://${serviceState.ip}:${serviceState.port}"
                val qrUrl = "$url/#pair=${serviceState.qrPairToken}"
                Text("Bilgisayarınızda açın", style = MaterialTheme.typography.titleSmall)
                Text("Yerel IP", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                CopyableUrlRow(url)
                if (serviceState.mdnsAvailable) {
                    Text("mDNS", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    CopyableUrlRow("http://droptab.local:${serviceState.port}")
                }
                QrCodeImage(qrUrl, Modifier.align(Alignment.CenterHorizontally))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text("Eşleştirme PIN’i", style = MaterialTheme.typography.labelLarge)
                        Text(formatPairingPin(serviceState.pin), style = NumericStyle.copy(fontSize = MaterialTheme.typography.headlineMedium.fontSize))
                    }
                    OutlinedButton(onClick = onRefreshPin, modifier = Modifier.height(48.dp)) { Text("Yeni PIN") }
                }
            }
        }
    }
}

@Composable
private fun CopyableUrlRow(url: String) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            url,
            modifier = Modifier.weight(1f),
            style = NumericStyle,
            color = MaterialTheme.colorScheme.primary,
        )
        TextButton(
            onClick = {
                context.getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("DropTab URL", url))
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text("Kopyala")
        }
    }
}

@Composable
private fun ProCard(
    entitlement: ProEntitlementState,
    price: String?,
    message: String?,
    onPurchase: () -> Unit,
    onRestore: () -> Unit,
) {
    SurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("DropTab Pro", style = MaterialTheme.typography.titleLarge)
                if (entitlement == ProEntitlementState.Pending) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        shape = RoundedCornerShape(50),
                    ) {
                        Text("Ödeme beklemede", modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
                    }
                } else {
                    Text(
                        if (entitlement == ProEntitlementState.Pro) "Pro etkin" else "İsteğe bağlı yükseltme",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "Toplu ZIP indirme, klasör aktarımı ve cihazda isteğe bağlı son 50 metin kaydı. Ücretsiz temel aktarım özellikleri açık kalır.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!message.isNullOrBlank()) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            Button(
                onClick = onPurchase,
                enabled = entitlement != ProEntitlementState.Pro,
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) {
                Text(if (entitlement == ProEntitlementState.Pro) "Pro etkin" else "Tek seferlik satın al${price?.let { " · $it" }.orEmpty()}")
            }
            OutlinedButton(
                onClick = onRestore,
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) {
                Text("Satın almaları geri yükle")
            }
        }
    }
}

@Composable
private fun SessionCard(label: String, onDisconnect: () -> Unit) {
    SurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Onaylı yerel oturum", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(10.dp))
            OutlinedButton(
                onClick = onDisconnect,
                modifier = Modifier.height(48.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Bağlantıyı Kes") }
        }
    }
}

@Composable
private fun SharingCard(
    sharedFiles: List<SharedFileEntry>,
    hasRunningService: Boolean,
    onPickPhotos: () -> Unit,
    onPickDocuments: () -> Unit,
    onPickFolder: () -> Unit,
    isPro: Boolean,
    scanningFolder: Boolean,
    onRemove: (SharedFileEntry) -> Unit,
) {
    SurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Telefondan bilgisayara", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Yalnızca seçtiğiniz dosyalar paylaşılır.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onPickPhotos,
                    enabled = hasRunningService,
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("Fotoğraf / Video") }
                OutlinedButton(
                    onClick = onPickDocuments,
                    enabled = hasRunningService,
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("Dosya seç") }
            }
            OutlinedButton(
                onClick = onPickFolder,
                enabled = hasRunningService && isPro && !scanningFolder,
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) {
                Text(when {
                    scanningFolder -> "Klasör taranıyor…"
                    isPro -> "Klasör seç · Pro"
                    else -> "Klasör aktarımı · Pro"
                })
            }
            if (!hasRunningService) {
                Text("Dosya seçmek için önce sunucuyu başlatın.", style = MaterialTheme.typography.bodySmall)
            }
            if (sharedFiles.isEmpty()) {
                Text("Paylaşıma hazır dosya yok.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                sharedFiles.forEach { file -> SharedFileRow(file, onRemove) }
            }
        }
    }
}

@Composable
private fun SharedFileRow(file: SharedFileEntry, onRemove: (SharedFileEntry) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                listOfNotNull(file.relativePath?.takeIf(String::isNotBlank), file.displayName ?: "Paylaşılan dosya")
                    .joinToString("/"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                file.sizeBytes?.let(::formatByteCount) ?: "Boyut bilinmiyor",
                style = NumericStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = { onRemove(file) }, modifier = Modifier.height(48.dp)) { Text("Kaldır") }
    }
}

@Composable
private fun TransferCard(
    serviceState: ServiceState,
    dismissedErrors: MutableList<String>,
    onCancel: (String) -> Unit,
) {
    val transfers = (serviceState as? ServiceState.Running)?.transfers.orEmpty().takeLast(10).asReversed()
    SurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Aktarımlar", style = MaterialTheme.typography.titleLarge)
            if (transfers.isEmpty()) {
                Text("Henüz aktarım yok.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                transfers.forEach { transfer ->
                    TransferRow(transfer, dismissedErrors, onCancel)
                }
            }
        }
    }
}

@Composable
private fun TransferRow(
    transfer: TransferProgress,
    dismissedErrors: MutableList<String>,
    onCancel: (String) -> Unit,
) {
    val direction = when (transfer.direction) {
        TransferDirection.UPLOAD -> "PC → Telefon"
        TransferDirection.DOWNLOAD -> "Telefon → PC"
    }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(transfer.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(direction, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                when (transfer.status) {
                    TransferStatus.IN_PROGRESS -> "Devam ediyor"
                    TransferStatus.COMPLETED -> "Tamamlandı"
                    TransferStatus.FAILED -> "Hata"
                    TransferStatus.CANCELLED -> "İptal edildi"
                },
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${formatByteCount(transfer.bytesTransferred)} / ${formatByteCount(transfer.totalBytes)} · %${transfer.percentComplete}",
                modifier = Modifier.weight(1f),
                style = NumericStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
            )
            if (transfer.status == TransferStatus.IN_PROGRESS) {
                TextButton(onClick = { onCancel(transfer.transferId) }, modifier = Modifier.height(48.dp)) { Text("İptal") }
            }
        }
        LinearProgressIndicator(
            progress = { transfer.percentComplete.toFloat() / 100f },
            modifier = Modifier.fillMaxWidth(),
        )
        val errorReason = transfer.errorReason
        if (transfer.status == TransferStatus.FAILED && errorReason != null && transfer.transferId !in dismissedErrors) {
            ErrorBanner("Hata · $errorReason") { dismissedErrors.add(transfer.transferId) }
        }
    }
}

@Composable
private fun TextBridgeCard(
    activeTexts: List<IncomingText>,
    isPro: Boolean,
    historySnapshot: TextHistorySnapshot,
    onHistoryToggle: (Boolean) -> Unit,
    onClearHistory: () -> Unit,
    outgoingText: String,
    onOutgoingTextChange: (String) -> Unit,
    onSend: () -> Unit,
    canSend: Boolean,
    onCopy: (String) -> Unit,
    clipboardFeedback: Boolean,
    onFeedbackDismiss: () -> Unit,
) {
    SurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Metin ve link köprüsü", style = MaterialTheme.typography.titleLarge)
                Text("PC ile metin veya bağlantı paylaşın.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedTextField(
                value = outgoingText,
                onValueChange = onOutgoingTextChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Telefondan gönder") },
                minLines = 2,
                maxLines = 5,
            )
            Button(onClick = onSend, enabled = canSend, modifier = Modifier.fillMaxWidth().height(50.dp)) {
                Text("Gönder")
            }
            if (clipboardFeedback) {
                Text("Panoya kopyalandı.", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = onFeedbackDismiss, modifier = Modifier.height(48.dp)) { Text("Kapat") }
            }
            if (activeTexts.isNotEmpty()) {
                Text("Son aktif metin", style = MaterialTheme.typography.titleSmall)
                activeTexts.take(1).forEach { message ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(message.device, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(message.text, style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = { onCopy(message.text) }, modifier = Modifier.height(48.dp)) { Text("Panoya kopyala") }
                    }
                }
            }
            if (isPro) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Metin geçmişi", style = MaterialTheme.typography.titleSmall)
                        Text("İsteğe bağlı · Bu cihazda saklanır · Son 50 kayıt", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = historySnapshot.enabled, onCheckedChange = onHistoryToggle)
                }
                if (historySnapshot.enabled) {
                    if (historySnapshot.entries.isEmpty()) {
                        Text("Henüz geçmiş kaydı yok.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        historySnapshot.entries.forEach { entry ->
                            TextHistoryRow(entry, onCopy)
                        }
                        OutlinedButton(onClick = onClearHistory, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                            Text("Geçmişi temizle")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TextHistoryRow(entry: TextHistoryEntry, onCopy: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(entry.source, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(entry.createdAtMillis)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { onCopy(entry.text) }, modifier = Modifier.height(48.dp)) { Text("Kopyala") }
        }
        Text(entry.text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ErrorBanner(message: String, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(message, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onDismiss, modifier = Modifier.size(width = 56.dp, height = 48.dp)) { Text("Kapat") }
        }
    }
}

@Composable
private fun SectionTitle(title: String, count: Int) {
    Text("$title · $count", style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun SurfaceCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) { content() }
    }
}

private fun onPickedUris(context: android.content.Context, uris: List<Uri>) {
    if (uris.isEmpty()) return
    uris.forEach { uri ->
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    DropTabService.addSelectedUris(context, uris.map(Uri::toString))
}
