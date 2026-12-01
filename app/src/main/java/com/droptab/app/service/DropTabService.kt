package com.droptab.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.droptab.app.R
import com.droptab.app.DropTabApp
import com.droptab.app.billing.ProEntitlementState
import com.droptab.app.network.LocalNetworkResolver
import com.droptab.app.network.LocalNetworkStatus
import com.droptab.app.network.MdnsServiceAdvertiser
import com.droptab.app.server.DropTabServer
import com.droptab.app.server.WebAssetProvider
import com.droptab.app.session.ActiveSession
import com.droptab.app.session.PendingPairRequest
import com.droptab.app.session.SessionEvent
import com.droptab.app.session.SessionManager
import com.droptab.app.session.SharedFileEntry
import com.droptab.app.session.SharedFileRegistry
import com.droptab.app.storage.DataStorePendingTransferStore
import com.droptab.app.storage.IncomingFileWriter
import com.droptab.app.storage.MediaStoreTransferStorage
import com.droptab.app.storage.RelativePathSanitizer
import com.droptab.app.storage.SelectedFolderFile
import com.droptab.app.storage.TransferProgress
import com.droptab.app.storage.TransferStatus
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface ServiceState {
    data object Stopped : ServiceState
    data class Running(
        val ip: String,
        val port: Int,
        val pin: String,
        val activeSessions: Int,
        val transfers: List<TransferProgress>,
        val qrPairToken: String = "",
        val mdnsAvailable: Boolean = false,
    ) : ServiceState
    data class Error(val message: String) : ServiceState
}

sealed interface SharedContentState {
    data object Idle : SharedContentState
    data class Ready(val content: SharedContent) : SharedContentState
    data class RequiresReselection(val uri: String, val message: String) : SharedContentState
}

/** User-started local transfer server and transient Share Sheet URI handoff. */
class DropTabService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var startJob: Job? = null
    private var monitorJob: Job? = null
    private var activeSessionsJob: Job? = null
    private var pendingRequestsJob: Job? = null
    private var sharedFilesJob: Job? = null
    private var shutdownJob: Job? = null
    private val shareDrainMutex = Mutex()
    private var sessionManager: SessionManager? = null
    private var sharedFileRegistry: SharedFileRegistry? = null
    private var sessionEventsJob: Job? = null
    private var server: DropTabServer? = null
    private var mdnsAdvertiser: MdnsServiceAdvertiser? = null
    private var foregroundStarted = false
    private val shuttingDown = AtomicBoolean(false)
    private val selectedUris = linkedSetOf<String>()
    private val selectedRelativePaths = mutableMapOf<String, String>()
    private val pendingUris = linkedSetOf<String>()
    private var selectedShareSessionId: String? = null
    private var pendingSharedText: String? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                captureShareIntent(intent)
                if (shutdownJob?.isActive == true) return START_NOT_STICKY
                if (startJob?.isActive != true && server == null) {
                    shuttingDown.set(false)
                    mutableState.value = ServiceState.Stopped
                    beginForeground()
                    startJob = serviceScope.launch { startServer(startId) }
                } else if (state.value is ServiceState.Running) {
                    refreshNotification(state.value)
                }
            }
            ACTION_STOP -> requestStop(startId)
            ACTION_APPROVE_PAIR -> intent.getStringExtra(EXTRA_REQUEST_ID)?.let { sessionManager?.approve(it) }
            ACTION_REJECT_PAIR -> intent.getStringExtra(EXTRA_REQUEST_ID)?.let { sessionManager?.reject(it) }
            ACTION_REVOKE_SESSION -> intent.getStringExtra(EXTRA_SESSION_ID)?.let { sessionManager?.revokeSession(it) }
            ACTION_NEW_PIN -> refreshPin()
            ACTION_CANCEL_TRANSFER -> intent.getStringExtra(EXTRA_TRANSFER_ID)?.let { server?.cancelTransfer(it) }
            ACTION_ADD_SHARED_URIS -> {
                val values = intent.getStringArrayListExtra(EXTRA_URIS).orEmpty()
                val relativePaths = intent.getStringArrayListExtra(EXTRA_RELATIVE_PATHS).orEmpty()
                addSelectedUris(values, relativePaths)
            }
            ACTION_REMOVE_SHARED_URI -> intent.getStringExtra(EXTRA_URI)?.let(::removeSelectedUri)
            ACTION_SEND_TEXT -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                val text = intent.getStringExtra(EXTRA_TEXT)
                if (sessionId != null && text != null) {
                    serviceScope.launch { sessionManager?.sendTextToSession(sessionId, text) }
                }
            }
            else -> stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        requestStop(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopMdnsAdvertiser()
        startJob?.cancel()
        monitorJob?.cancel()
        activeSessionsJob?.cancel()
        pendingRequestsJob?.cancel()
        sharedFilesJob?.cancel()
        sessionEventsJob?.cancel()
        if (instance === this) instance = null
        if (server == null && state.value !is ServiceState.Error) {
            mutableState.value = ServiceState.Stopped
            mutableActiveSessions.value = emptyList()
            mutablePendingApprovals.value = emptyList()
            mutableSharedFiles.value = emptyList()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun startServer(startId: Int) {
        try {
            val networkStatus = withContext(Dispatchers.IO) { LocalNetworkResolver(this@DropTabService).resolve() }
            val ip = when (networkStatus) {
                is LocalNetworkStatus.Available -> networkStatus.primaryAddress
                LocalNetworkStatus.PermissionDenied -> throw ServiceStartException("Yerel ağ izni reddedildi.")
                LocalNetworkStatus.Unavailable -> throw ServiceStartException("Kullanılabilir bir özel IPv4 yerel ağ adresi bulunamadı.")
            }

            val advertiser = MdnsServiceAdvertiser(this@DropTabService, SERVER_PORT, ip)
            mdnsAdvertiser = advertiser
            val mdnsAvailable = withContext(Dispatchers.IO) { advertiser.startAddressResponder() }
            if (shuttingDown.get()) {
                stopMdnsAdvertiser()
                return
            }
            val allowedHostPorts = buildSet {
                add("$ip:$SERVER_PORT")
                if (mdnsAvailable) add("droptab.local:$SERVER_PORT")
            }

            val sessions = SessionManager()
            val sharedFiles = SharedFileRegistry()
            val storage = MediaStoreTransferStorage(this, onUriReadPermissionFailure = { uri ->
                reportShareReadFailure(ShareUriReadResult.RequiresReselection(uri))
            })
            val fileWriter = IncomingFileWriter(storage, DataStorePendingTransferStore(this))
            val newServer = DropTabServer(
                port = SERVER_PORT,
                allowedHostPorts = allowedHostPorts,
                bindHost = ip,
                sessionManager = sessions,
                sharedFiles = sharedFiles,
                incomingFileWriter = fileWriter,
                transferStorage = storage,
                webAssetProvider = WebAssetProvider { path ->
                    runCatching { assets.open("web/$path") }.getOrNull()
                },
                isProEntitled = {
                    (application as? DropTabApp)?.billingManager?.entitlementState?.value == ProEntitlementState.Pro
                },
            )
            sessionManager = sessions
            sharedFileRegistry = sharedFiles
            server = newServer
            withContext(Dispatchers.IO) { newServer.start(wait = false) }
            if (shuttingDown.get()) return
            withContext(Dispatchers.IO) { advertiser.registerDnsSdService() }
            if (shuttingDown.get()) return

            val credentials = sessions.generatePairingCredentials()
            val running = ServiceState.Running(
                ip = ip,
                port = SERVER_PORT,
                pin = credentials.pin,
                activeSessions = sessions.activeSessions.value.size,
                transfers = newServer.transferProgress.value,
                qrPairToken = credentials.qrPairToken,
                mdnsAvailable = mdnsAvailable,
            )
            mutableState.value = running
            monitorJob?.cancel()
            monitorJob = serviceScope.launch {
                combine(sessions.activeSessions, newServer.transferProgress) { active, transfers ->
                    val currentState = mutableState.value as? ServiceState.Running
                    ServiceState.Running(
                        ip = ip,
                        port = SERVER_PORT,
                        pin = currentState?.pin ?: credentials.pin,
                        activeSessions = active.size,
                        transfers = transfers,
                        qrPairToken = currentState?.qrPairToken ?: credentials.qrPairToken,
                        mdnsAvailable = mdnsAvailable,
                    )
                }.collect { nextState ->
                    mutableState.value = nextState
                    refreshNotification(nextState)
                }
            }
            activeSessionsJob?.cancel()
            activeSessionsJob = serviceScope.launch {
                sessions.activeSessions.collect { active ->
                    mutableActiveSessions.value = active
                    val activeIds = active.mapTo(mutableSetOf()) { it.sessionId }
                    val targetSessionId = selectedShareSessionId
                        ?.takeIf(activeIds::contains)
                        ?: active.firstOrNull()?.sessionId
                    val targetChanged = targetSessionId != selectedShareSessionId
                    if (targetChanged) {
                        selectedShareSessionId = targetSessionId
                        sharedFiles.entriesState.value
                            .map { it.sessionId }
                            .distinct()
                            .filter { it != targetSessionId }
                            .forEach(sharedFiles::removeForSession)
                        synchronized(selectedUris) { pendingUris.addAll(selectedUris) }
                    }
                    val hasPendingShares = synchronized(selectedUris) { pendingUris.isNotEmpty() } ||
                        !pendingSharedText.isNullOrBlank()
                    if (targetSessionId != null && (targetChanged || hasPendingShares)) drainPendingShares(targetSessionId)
                }
            }
            pendingRequestsJob?.cancel()
            pendingRequestsJob = serviceScope.launch {
                sessions.pendingRequests.collect { mutablePendingApprovals.value = it }
            }
            sharedFilesJob?.cancel()
            sharedFilesJob = serviceScope.launch {
                sharedFiles.entriesState.collect { mutableSharedFiles.value = it }
            }
            sessionEventsJob?.cancel()
            sessionEventsJob = serviceScope.launch {
                sessions.events.collect { event -> mutableSessionEvents.emit(event) }
            }
            refreshNotification(running)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = (failure as? ServiceStartException)?.message
                ?: "DropTab sunucusu başlatılamadı: ${failure.message ?: "bilinmeyen hata"}"
            stopMdnsAdvertiser()
            withContext(Dispatchers.IO) {
                runCatching { server?.stop(0, 500) }
                sessionManager?.close()
            }
            server = null
            sessionManager = null
            sharedFileRegistry = null
            mutableState.value = ServiceState.Error(message)
            refreshNotification(ServiceState.Error(message))
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            stopSelfResult(startId)
        }
    }

    private fun captureShareIntent(intent: Intent) {
        when (val parsed = ShareIntentParser.parse(intent)) {
            is ShareIntentParseResult.Shared -> {
                mutableSharedContent.value = SharedContentState.Ready(parsed.content)
                if (!parsed.content.text.isNullOrBlank()) pendingSharedText = parsed.content.text
                addSelectedUris(parsed.content.uris)
            }
            ShareIntentParseResult.Empty -> mutableSharedContent.value = SharedContentState.Idle
            ShareIntentParseResult.Unsupported -> Unit
        }
    }

    private fun addSelectedUris(uris: Collection<String>, relativePaths: List<String> = emptyList()) {
        if (relativePaths.any(String::isNotBlank) &&
            (application as? DropTabApp)?.billingManager?.entitlementState?.value != ProEntitlementState.Pro
        ) {
            mutableUiError.value = "Klasör aktarımı DropTab Pro özelliğidir."
            return
        }
        synchronized(selectedUris) {
            uris.filter { it.startsWith("content://", ignoreCase = true) }
                .forEachIndexed { index, uri ->
                    selectedUris.add(uri)
                    pendingUris.add(uri)
                    val relativePath = RelativePathSanitizer.sanitizeDirectoryPath(relativePaths.getOrNull(index))
                    if (relativePath.isNullOrBlank()) selectedRelativePaths.remove(uri)
                    else selectedRelativePaths[uri] = relativePath
                }
        }
        val sessionId = selectedShareSessionId ?: mutableActiveSessions.value.firstOrNull()?.sessionId
        if (sessionId != null) drainPendingShares(sessionId)
    }

    private fun drainPendingShares(sessionId: String) {
        serviceScope.launch {
            shareDrainMutex.withLock {
                if (selectedShareSessionId != sessionId) return@withLock
                while (true) {
                    val uris = synchronized(selectedUris) { pendingUris.toList() }
                    if (uris.isEmpty()) break
                    for (value in uris) {
                        try {
                            val relativePath = synchronized(selectedUris) { selectedRelativePaths[value] }
                            val entry = withContext(Dispatchers.IO) { describeSelectedUri(value, sessionId, relativePath) }
                            if (selectedShareSessionId != sessionId) return@withLock
                            sharedFileRegistry?.register(entry)
                            synchronized(selectedUris) { pendingUris.remove(value) }
                        } catch (_: SecurityException) {
                            reportShareReadFailure(ShareUriReadResult.RequiresReselection(value))
                            synchronized(selectedUris) { pendingUris.remove(value) }
                        } catch (failure: Exception) {
                            mutableUiError.value = "Dosya bilgisi okunamadı. Dosyayı yeniden seçin."
                            synchronized(selectedUris) { pendingUris.remove(value) }
                        }
                    }
                }
                val text = pendingSharedText
                if (!text.isNullOrBlank() && selectedShareSessionId == sessionId &&
                    sessionManager?.sendTextToSession(sessionId, text) == true
                ) {
                    pendingSharedText = null
                }
            }
        }
    }

    private fun describeSelectedUri(value: String, sessionId: String, relativePath: String?): SharedFileEntry {
        val uri = Uri.parse(value)
        var displayName = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "Paylaşılan dosya"
        var size: Long? = null
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.stringColumn(OpenableColumns.DISPLAY_NAME)?.takeIf(String::isNotBlank)?.let { displayName = it }
                size = cursor.longColumn(OpenableColumns.SIZE)?.takeIf { it >= 0L }
            }
        }
        return SharedFileEntry(
            fileId = value,
            sessionId = sessionId,
            displayName = displayName,
            sizeBytes = size,
            mimeType = contentResolver.getType(uri),
            relativePath = relativePath,
        )
    }

    private fun removeSelectedUri(value: String) {
        synchronized(selectedUris) {
            selectedUris.remove(value)
            selectedRelativePaths.remove(value)
            pendingUris.remove(value)
        }
        sharedFileRegistry?.remove(value)
    }

    private fun refreshPin() {
        val credentials = sessionManager?.generatePairingCredentials() ?: return
        val current = mutableState.value as? ServiceState.Running ?: return
        val updated = current.copy(pin = credentials.pin, qrPairToken = credentials.qrPairToken)
        mutableState.value = updated
        refreshNotification(updated)
    }

    private fun requestStop(startId: Int) {
        if (shutdownJob?.isActive == true) return
        shuttingDown.set(true)
        startJob?.cancel()
        val activeServer = server
        val activeSessions = sessionManager
        val controller = ServiceShutdownController(
            stopAccepting = { activeServer?.stopAccepting() },
            cancelTransfers = { activeServer?.cancelActiveTransfers() },
            invalidateSessions = { activeSessions?.invalidateAll() },
            stopServer = { grace, timeout ->
                withContext(Dispatchers.IO) { activeServer?.stop(grace, timeout) }
            },
            stopService = {
                stopMdnsAdvertiser()
                server = null
                sessionManager = null
                sharedFileRegistry = null
                mutableState.value = ServiceState.Stopped
                mutableSharedContent.value = SharedContentState.Idle
                mutableActiveSessions.value = emptyList()
                mutablePendingApprovals.value = emptyList()
                mutableSharedFiles.value = emptyList()
                mutableUiError.value = null
                selectedUris.clear()
                selectedRelativePaths.clear()
                pendingUris.clear()
                selectedShareSessionId = null
                pendingSharedText = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
                stopSelfResult(startId)
            },
        )
        shutdownJob = serviceScope.launch { controller.shutdown() }
    }

    private fun stopMdnsAdvertiser() {
        val advertiser = mdnsAdvertiser ?: return
        mdnsAdvertiser = null
        advertiser.stop()
    }

    private fun beginForeground() {
        if (foregroundStarted) return
        startForeground(
            NOTIFICATION_ID,
            buildNotification(state.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        foregroundStarted = true
    }

    private fun refreshNotification(current: ServiceState) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(current))
    }

    private fun buildNotification(current: ServiceState): Notification {
        val stopIntent = Intent(this, DropTabService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Durdur", stopPendingIntent).build())
        when (current) {
            ServiceState.Stopped -> builder.setContentText("Yerel sunucu hazırlanıyor…")
            is ServiceState.Error -> builder.setContentText(current.message)
            is ServiceState.Running -> {
                val activeTransfer = current.transfers.firstOrNull { it.status == TransferStatus.IN_PROGRESS }
                val detail = if (activeTransfer != null) {
                    "${activeTransfer.fileName}: %${activeTransfer.percentComplete}"
                } else {
                    "${current.activeSessions} bağlı cihaz"
                }
                builder.setContentText("${current.ip}:${current.port} · $detail")
            }
        }
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "DropTab aktarımı", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private class ServiceStartException(message: String) : Exception(message)

    private fun Cursor.stringColumn(column: String): String? {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getString(index) else null
    }

    private fun Cursor.longColumn(column: String): Long? {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getLong(index) else null
    }

    companion object {
        const val ACTION_START = "com.droptab.app.action.START"
        const val ACTION_STOP = "com.droptab.app.action.STOP"
        private const val ACTION_APPROVE_PAIR = "com.droptab.app.action.APPROVE_PAIR"
        private const val ACTION_REJECT_PAIR = "com.droptab.app.action.REJECT_PAIR"
        private const val ACTION_REVOKE_SESSION = "com.droptab.app.action.REVOKE_SESSION"
        private const val ACTION_NEW_PIN = "com.droptab.app.action.NEW_PIN"
        private const val ACTION_CANCEL_TRANSFER = "com.droptab.app.action.CANCEL_TRANSFER"
        private const val ACTION_ADD_SHARED_URIS = "com.droptab.app.action.ADD_SHARED_URIS"
        private const val EXTRA_RELATIVE_PATHS = "relative_paths"
        private const val ACTION_REMOVE_SHARED_URI = "com.droptab.app.action.REMOVE_SHARED_URI"
        private const val ACTION_SEND_TEXT = "com.droptab.app.action.SEND_TEXT"
        private const val EXTRA_REQUEST_ID = "request_id"
        private const val EXTRA_SESSION_ID = "session_id"
        private const val EXTRA_TRANSFER_ID = "transfer_id"
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_TEXT = "text"
        const val SERVER_PORT = 8080
        private const val CHANNEL_ID = "droptab_transfer"
        private const val NOTIFICATION_ID = 301
        private const val STOP_REQUEST_CODE = 302

        private var instance: DropTabService? = null
        private val mutableState = MutableStateFlow<ServiceState>(ServiceState.Stopped)
        val state: StateFlow<ServiceState> = mutableState.asStateFlow()
        private val mutableSharedContent = MutableStateFlow<SharedContentState>(SharedContentState.Idle)
        val sharedContent: StateFlow<SharedContentState> = mutableSharedContent.asStateFlow()
        private val mutableActiveSessions = MutableStateFlow<List<ActiveSession>>(emptyList())
        val activeSessions: StateFlow<List<ActiveSession>> = mutableActiveSessions.asStateFlow()
        private val mutablePendingApprovals = MutableStateFlow<List<PendingPairRequest>>(emptyList())
        val pendingApprovals: StateFlow<List<PendingPairRequest>> = mutablePendingApprovals.asStateFlow()
        private val mutableSharedFiles = MutableStateFlow<List<SharedFileEntry>>(emptyList())
        val sharedFiles: StateFlow<List<SharedFileEntry>> = mutableSharedFiles.asStateFlow()
        private val mutableSessionEvents = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 128)
        val sessionEvents: SharedFlow<SessionEvent> = mutableSessionEvents.asSharedFlow()
        private val mutableUiError = MutableStateFlow<String?>(null)
        val uiError: StateFlow<String?> = mutableUiError.asStateFlow()

        fun reportShareReadFailure(result: ShareUriReadResult.RequiresReselection) {
            mutableSharedContent.value = SharedContentState.RequiresReselection(result.uri, result.message)
        }

        fun clearSharedContent() {
            mutableSharedContent.value = SharedContentState.Idle
        }

        fun dismissUiError() {
            mutableUiError.value = null
        }

        fun reportUiError(message: String) {
            mutableUiError.value = message
        }

        fun start(context: android.content.Context) {
            val intent = Intent(context, DropTabService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: android.content.Context) = command(context, ACTION_STOP)

        fun approvePair(context: android.content.Context, requestId: String) =
            command(context, ACTION_APPROVE_PAIR) { putExtra(EXTRA_REQUEST_ID, requestId) }

        fun rejectPair(context: android.content.Context, requestId: String) =
            command(context, ACTION_REJECT_PAIR) { putExtra(EXTRA_REQUEST_ID, requestId) }

        fun revokeSession(context: android.content.Context, sessionId: String) =
            command(context, ACTION_REVOKE_SESSION) { putExtra(EXTRA_SESSION_ID, sessionId) }

        fun generateNewPin(context: android.content.Context) = command(context, ACTION_NEW_PIN)

        fun cancelTransfer(context: android.content.Context, transferId: String) =
            command(context, ACTION_CANCEL_TRANSFER) { putExtra(EXTRA_TRANSFER_ID, transferId) }

        fun addSelectedUris(context: android.content.Context, uris: List<String>) {
            addSelectedFiles(context, uris.map { SelectedFolderFile(it, "") })
        }

        fun addSelectedFiles(context: android.content.Context, files: List<SelectedFolderFile>) {
            files.chunked(100).forEach { batch ->
                command(context, ACTION_ADD_SHARED_URIS) {
                    putStringArrayListExtra(EXTRA_URIS, ArrayList(batch.map(SelectedFolderFile::uri)))
                    putStringArrayListExtra(EXTRA_RELATIVE_PATHS, ArrayList(batch.map(SelectedFolderFile::relativePath)))
                }
            }
        }

        fun removeSelectedUri(context: android.content.Context, uri: String) =
            command(context, ACTION_REMOVE_SHARED_URI) { putExtra(EXTRA_URI, uri) }

        fun sendText(context: android.content.Context, sessionId: String, text: String) =
            command(context, ACTION_SEND_TEXT) {
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_TEXT, text)
            }

        private fun command(context: android.content.Context, action: String, extras: Intent.() -> Unit = {}) {
            context.startService(Intent(context, DropTabService::class.java).setAction(action).apply(extras))
        }
    }
}
