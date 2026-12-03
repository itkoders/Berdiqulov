package com.example

import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.local.ActiveAuthSession
import com.example.data.local.ActivePortalSession
import com.example.data.local.AppThemeMode
import com.example.data.local.PreferencesStore
import com.example.data.remote.CenterRepository
import com.example.data.remote.TalimNazoratiApi
import com.example.data.remote.GoogleAuthHelper
import com.example.data.remote.authStateFlow
import com.example.domain.model.AssessmentTest
import com.example.domain.model.ParentPortalSnapshot
import com.example.domain.model.StudentAnalytics
import com.example.domain.model.StudentRecord
import com.example.domain.model.TestMode
import com.example.notifications.AppNotificationHelper
import com.example.notifications.NotificationSettings
import com.example.ui.components.EmptyStateCard
import com.example.ui.components.TalimTopBar
import com.example.ui.components.WinterFrostBackdrop
import com.example.ui.screens.AdminPanelScreen
import com.example.ui.screens.AttendanceScreen
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.GroupsScreen
import com.example.ui.screens.HomeworkScreen
import com.example.ui.screens.MenuDestination
import com.example.ui.screens.NotificationsScreen
import com.example.ui.screens.OmrScannerScreen
import com.example.ui.screens.OnlineTestRunnerScreen
import com.example.ui.screens.ParentPortalContent
import com.example.ui.screens.ParentPortalHostScreen
import com.example.ui.screens.PaymentsScreen
import com.example.ui.screens.RankingScreen
import com.example.ui.screens.RaschAnalysisScreen
import com.example.ui.screens.ReportsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.StudentDetailScreen
import com.example.ui.screens.StudentsScreen
import com.example.ui.screens.TestsScreen
import com.example.ui.theme.TalimNazoratiTheme
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.SessionData
import com.example.ui.viewmodel.UiState
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

enum class BottomTab(
    val route: String,
    val labelUz: String,
    val icon: ImageVector
) {
    HOME("tab_home", "Bosh sahifa", Icons.Default.Home),
    PROFILE("tab_profile", "Profil", Icons.Default.Person),
    RANKING("tab_ranking", "Reyting", Icons.Default.EmojiEvents),
    MESSAGES("tab_messages", "Xabarlar", Icons.Default.Notifications),
    REPORT("tab_report", "Hisobot", Icons.Default.Assessment)
}

private data class AppUpdateInfo(val versionCode: Long, val downloadUrl: String)

class MainActivity : ComponentActivity() {
    private var updateInfo by mutableStateOf<AppUpdateInfo?>(null)
    private var pendingUpdateDownloadId: Long? = null
    private var lastPromptedUpdateCode: Long = 0L

    private val updateDownloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (completedId == pendingUpdateDownloadId) installDownloadedUpdate(completedId)
        }
    }

    private fun installedVersionCode(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }

    private suspend fun fetchLatestAppRelease(): Pair<Long, String>? = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("https://api.github.com/repos/itkoders/Berdiqulov/releases/latest").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Talim-Nazorati-Android")
            }
            if (connection.responseCode !in 200..299) return@withContext null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val release = JSONObject(body)
            val tag = release.optString("tag_name")
            val code = tag.substringAfterLast('.').toLongOrNull() ?: return@withContext null
            val assets = release.optJSONArray("assets") ?: return@withContext null
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                if (asset.optString("name") == "talim-nazorati.apk") {
                    val downloadUrl = asset.optString("browser_download_url")
                    if (downloadUrl.startsWith("https://")) return@withContext code to downloadUrl
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun checkForAppUpdate() {
        lifecycleScope.launch {
            var release: Pair<Long, String>? = null
            repeat(3) { attempt ->
                if (release == null) {
                    release = fetchLatestAppRelease()
                    if (release == null && attempt < 2) kotlinx.coroutines.delay(2500L * (attempt + 1))
                }
            }
            val (newCode, downloadUrl) = release ?: return@launch
            if (newCode <= installedVersionCode() || newCode <= lastPromptedUpdateCode) return@launch
            updateInfo = AppUpdateInfo(newCode, downloadUrl)
        }
    }

    private fun downloadAppUpdate(downloadUrl: String) {
        try {
            val request = DownloadManager.Request(Uri.parse(downloadUrl))
                .setTitle("TA'LIM NAZORATI yangilanmoqda")
                .setDescription("Yangi versiya yuklab olinmoqda")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, "talim-nazorati-update.apk")
                .setMimeType("application/vnd.android.package-archive")
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            pendingUpdateDownloadId = manager.enqueue(request)
        } catch (error: Exception) {
            AlertDialog.Builder(this)
                .setTitle("Yuklab olish amalga oshmadi")
                .setMessage(error.localizedMessage ?: "Internet aloqasini tekshiring.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun installDownloadedUpdate(downloadId: Long) {
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val query = DownloadManager.Query().setFilterById(downloadId)
        manager.query(query).use { cursor ->
            if (!cursor.moveToFirst()) return
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                AlertDialog.Builder(this)
                    .setTitle("Yangilash yuklanmadi")
                    .setMessage("Yuklab olishda xatolik yuz berdi. Internetni tekshirib, keyin qayta urinib ko'ring.")
                    .setPositiveButton("OK", null)
                    .show()
                return
            }
        }
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("O'rnatishga ruxsat kerak")
                .setMessage("Ilovani yangilash uchun ushbu manbadan APK o'rnatishga ruxsat bering. Keyin ilovaga qayting.")
                .setPositiveButton("Sozlamalar") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Keyinroq", null)
                .show()
            return
        }
        val apkUri = manager.getUriForDownloadedFile(downloadId) ?: return
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(installIntent)
    }

    private val pendingOpenTab = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pendingCrashReport = java.io.File(filesDir, "last_crash_report.txt")
        if (pendingCrashReport.exists()) {
            AlertDialog.Builder(this)
                .setTitle("TA'LIM NAZORATI avval kutilmaganda yopildi")
                .setMessage("Oldingi ishga tushishda xatolik yuz berdi. Sababini aniqlash uchun texnik hisobotni yuborishingiz mumkin. Hisobot avtomatik yuborilmaydi.")
                .setPositiveButton("Hisobotni yuborish") { _, _ ->
                    TalimNazoratiApp.sharePendingReport(this)
                }
                .setNegativeButton("Keyinroq", null)
                .show()
        }
        enableEdgeToEdge()
        AppNotificationHelper.ensureChannels(this)
        pendingOpenTab.value = intent?.getStringExtra(AppNotificationHelper.EXTRA_OPEN_TAB)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(updateDownloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(updateDownloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        }
        setContent {
            val context = LocalContext.current
            val prefs = remember(context) { PreferencesStore(context.applicationContext) }
            val themeMode by prefs.themeMode.collectAsStateWithLifecycle(initialValue = AppThemeMode.SYSTEM)
            val openTab by pendingOpenTab.collectAsStateWithLifecycle()
            TalimNazoratiTheme(themeMode = themeMode) {
                Box(Modifier.fillMaxSize()) {
                    AppContent(
                        pendingOpenTab = openTab,
                        onConsumeOpenTab = { pendingOpenTab.value = null }
                    )
                    updateInfo?.let { update ->
                        PremiumUpdateDialog(
                            versionCode = update.versionCode,
                            onLater = { updateInfo = null },
                            onUpdate = {
                                updateInfo = null
                                lastPromptedUpdateCode = update.versionCode
                                downloadAppUpdate(update.downloadUrl)
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checkForAppUpdate()
        pendingUpdateDownloadId?.let { id ->
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
                if (cursor.moveToFirst() && cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL) {
                    installDownloadedUpdate(id)
                }
            }
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(updateDownloadReceiver) } catch (_: IllegalArgumentException) { }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingOpenTab.value = intent.getStringExtra(AppNotificationHelper.EXTRA_OPEN_TAB)
    }
}

@Composable
fun AppContent(
    auth: FirebaseAuth = Firebase.auth,
    pendingOpenTab: String? = null,
    onConsumeOpenTab: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { PreferencesStore(context.applicationContext) }
    val repository = remember(context) { CenterRepository(context.applicationContext) }
    val credentialManager = remember(context) { CredentialManager.create(context) }

    var hasNotifPermission by remember {
        mutableStateOf(AppNotificationHelper.hasNotificationPermission(context))
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotifPermission = AppNotificationHelper.hasNotificationPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = granted || AppNotificationHelper.hasNotificationPermission(context)
    }
    val requestNotificationPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            hasNotifPermission = true
        }
    }

    val currentUser by auth.authStateFlow().collectAsStateWithLifecycle(initialValue = auth.currentUser)
    val portalSession by prefs.activePortalSession.collectAsStateWithLifecycle(initialValue = ActivePortalSession())
    val authSession by prefs.activeAuthSession.collectAsStateWithLifecycle(initialValue = ActiveAuthSession())
    val notificationSettings by prefs.notificationSettings.collectAsStateWithLifecycle(initialValue = NotificationSettings())
    var parentAuthFlowInFlight by remember { mutableStateOf(false) }

    val user = currentUser
    val hasPortalSession = portalSession.portalKey.isNotBlank()
    val hasRoleSession = authSession.role == "ADMIN" || authSession.role == "TEACHER"

    if (user == null || parentAuthFlowInFlight || (!hasPortalSession && !hasRoleSession)) {
        AuthScreen(
            onBeforeTeacherSignIn = { prefs.clearParentPortalSession() },
            onAuthSuccess = {},
            onParentAuthFlowStateChanged = { inFlight -> parentAuthFlowInFlight = inFlight },
            onVerifyAdminCode = { code, newCenterName ->
                val result = repository.verifyOrCreateAdminAccess(code, newCenterName)
                if (result.isSuccess) {
                    // Neon creates/validates the Admin profile and center before this session is saved.
                    val (centerId, adminKey) = result.getOrThrow()
                    prefs.saveAdminSession(centerId, adminKey)
                    Result.success(Unit)
                } else {
                    Result.failure(result.exceptionOrNull() ?: IllegalStateException("Kirish amalga oshmadi"))
                }
            },
            onVerifyParentPortal = { login, code ->
                val result = repository.verifyParentPortal(login, code)
                if (result.isSuccess) {
                    val (portalKey, snapshot) = result.getOrThrow()
                    prefs.saveParentPortalSession(portalKey, snapshot.portalLogin)
                    Result.success(Unit)
                } else {
                    Result.failure(result.exceptionOrNull() ?: IllegalStateException("Kirish amalga oshmadi"))
                }
            },
            onVerifyTeacherInvite = { login, code ->
                val result = repository.verifyAndClaimTeacherInvite(login, code)
                if (result.isSuccess) {
                    val invite = result.getOrThrow()
                    prefs.saveTeacherSession(invite.centerId)
                    Result.success(Unit)
                } else {
                    Result.failure(result.exceptionOrNull() ?: IllegalStateException("Kirish amalga oshmadi"))
                }
            }
        )
    } else if (hasPortalSession) {
        key(user.uid, portalSession.portalKey) {
            var isOnline by remember { mutableStateOf(MainViewModel.isDeviceOnline(context)) }
            DisposableEffect(context) {
                val unregister = MainViewModel.registerNetworkMonitor(context) { online -> isOnline = online }
                onDispose { unregister() }
            }
            var didPromptPortalPerm by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                if (!didPromptPortalPerm && !hasNotifPermission && notificationSettings.enabled) {
                    didPromptPortalPerm = true
                    requestNotificationPermission()
                }
            }
            var retryTrigger by remember { mutableStateOf(0) }
            var portalError by remember { mutableStateOf<String?>(null) }
            val portalFlow = remember(portalSession.portalKey, retryTrigger) {
                repository.observeParentPortal(portalSession.portalKey)
                    .catch { err ->
                        portalError = err.localizedMessage ?: "Kabinet ma'lumotlarini o'qishda xatolik"
                        emit(null)
                    }
            }
            val snapshot by portalFlow.collectAsStateWithLifecycle(initialValue = null)

            LaunchedEffect(snapshot, notificationSettings.enabled, notificationSettings.portalLiveAlertsEnabled) {
                val snap = snapshot ?: return@LaunchedEffect
                val digest = AppNotificationHelper.computePortalDigest(snap)
                val previous = notificationSettings.lastPortalDigest
                if (previous.isBlank()) {
                    prefs.updateLastPortalDigest(digest)
                } else if (digest != previous) {
                    if (notificationSettings.enabled && notificationSettings.portalLiveAlertsEnabled) {
                        val change = AppNotificationHelper.extractPortalChangeNotification(previous, snap)
                        if (change != null) {
                            val (title, body, type) = change
                            AppNotificationHelper.showCustomNotification(
                                context = context,
                                notificationId = (snap.id + digest).hashCode().let { kotlin.math.abs(it) % 800000 + 2000 },
                                channelId = AppNotificationHelper.channelIdForType(type),
                                title = title,
                                body = body,
                                categoryLabel = type.labelUz,
                                openTabRoute = AppNotificationHelper.TAB_PORTAL_ALERTS,
                                postSummary = false
                            )
                        }
                    }
                    prefs.updateLastPortalDigest(digest)
                }
            }

            var portalInitialTab by remember { mutableStateOf(0) }
            LaunchedEffect(pendingOpenTab) {
                if (pendingOpenTab == AppNotificationHelper.TAB_PORTAL_ALERTS) {
                    portalInitialTab = 3
                    onConsumeOpenTab()
                }
            }

            ParentPortalHostScreen(
                snapshot = snapshot,
                isLoading = snapshot == null && portalError == null,
                errorMessage = portalError,
                isOnline = isOnline,
                hasNotificationPermission = hasNotifPermission,
                portalLiveAlertsEnabled = notificationSettings.portalLiveAlertsEnabled,
                initialTab = portalInitialTab,
                onRequestNotificationPermission = requestNotificationPermission,
                onTogglePortalLiveAlerts = { enabled ->
                    scope.launch {
                        prefs.saveNotificationSettings(notificationSettings.copy(portalLiveAlertsEnabled = enabled))
                    }
                },
                onSendTestPortalNotification = {
                    if (!hasNotifPermission) {
                        requestNotificationPermission()
                    } else {
                        AppNotificationHelper.showTestNotification(context)
                    }
                },
                onExitPortal = {
                    GoogleAuthHelper.signOut(
                        credentialManager = credentialManager,
                        scope = scope,
                        onBeforeSignOut = { prefs.clearAllRoleSessions() }
                    )
                },
                onRetry = {
                    portalError = null
                    retryTrigger++
                }
            )
        }
    } else {
        key(user.uid) {
            AuthenticatedAppShell(
                currentUserId = user.uid,
                hasNotificationPermission = hasNotifPermission,
                onRequestNotificationPermission = requestNotificationPermission,
                pendingOpenTab = pendingOpenTab,
                onConsumeOpenTab = onConsumeOpenTab
            )
        }
    }
}

@Composable
private fun AuthenticatedAppShell(
    currentUserId: String,
    hasNotificationPermission: Boolean,
    onRequestNotificationPermission: () -> Unit,
    pendingOpenTab: String? = null,
    onConsumeOpenTab: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { PreferencesStore(context.applicationContext) }
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val viewModel: MainViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY])
                MainViewModel(
                    repository = CenterRepository(app),
                    preferencesStore = PreferencesStore(app),
                    currentUserId = currentUserId
                )
            }
        }
    )

    DisposableEffect(context) {
        viewModel.updateNetworkStatus(MainViewModel.isDeviceOnline(context))
        val unregister = MainViewModel.registerNetworkMonitor(context) { online ->
            viewModel.updateNetworkStatus(online)
        }
        onDispose { unregister() }
    }

    val uiState by viewModel.sessionState.collectAsStateWithLifecycle()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()
    val omrScanResult by viewModel.omrScanResult.collectAsStateWithLifecycle()
    val lastAttempt by viewModel.lastAttemptResult.collectAsStateWithLifecycle()
    val telegramConfig by viewModel.telegramConfig.collectAsStateWithLifecycle()
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val notificationSettings by viewModel.notificationSettings.collectAsStateWithLifecycle()
    val conflicts by viewModel.conflicts.collectAsStateWithLifecycle()
    val latestBackup by viewModel.latestBackup.collectAsStateWithLifecycle()

    var didPromptPermission by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!didPromptPermission && !hasNotificationPermission && notificationSettings.enabled) {
            didPromptPermission = true
            onRequestNotificationPermission()
        }
    }

    val dispatchedNotificationIds = remember { mutableSetOf<String>() }
    var baselineInitialized by remember { mutableStateOf(false) }
    LaunchedEffect(uiState, notificationSettings) {
        val success = uiState as? UiState.Success ?: return@LaunchedEffect
        val list = success.data.notifications
        if (!baselineInitialized) {
            baselineInitialized = true
            if (notificationSettings.lastSeenNotificationEpoch == 0L) {
                val baseline = list.maxOfOrNull { it.createdAtEpoch } ?: 1L
                viewModel.recordLastSeenNotificationEpoch(baseline)
                return@LaunchedEffect
            }
        }
        val fresh = AppNotificationHelper.filterNewUnreadNotifications(
            notifications = list,
            lastSeenEpoch = notificationSettings.lastSeenNotificationEpoch,
            alreadyDispatchedIds = dispatchedNotificationIds,
            settings = notificationSettings
        )
        if (fresh.isNotEmpty()) {
            fresh.takeLast(4).forEach { record ->
                AppNotificationHelper.showRecordNotification(context, record, notificationSettings)
            }
            fresh.forEach { dispatchedNotificationIds.add(it.id) }
            viewModel.recordLastSeenNotificationEpoch(fresh.maxOf { it.createdAtEpoch })
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearSnackbar()
    }

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: BottomTab.HOME.route

    var activeOnlineTest by remember { mutableStateOf<Pair<AssessmentTest, StudentRecord>?>(null) }
    var activeStudentDetailId by remember { mutableStateOf<String?>(null) }
    var activePortalPreview by remember { mutableStateOf<StudentAnalytics?>(null) }
    var activeOmrTestId by remember { mutableStateOf<String?>(null) }

    fun navigateToMenu(dest: MenuDestination) {
        val target = when (dest) {
            MenuDestination.STUDENTS -> BottomTab.PROFILE.route
            MenuDestination.REPORTS -> BottomTab.REPORT.route
            else -> dest.route
        }
        navController.navigate(target) {
            launchSingleTop = true
        }
    }

    fun navigateBottomTab(tab: BottomTab) {
        // NavHost is rendered only after session data is ready. Ignore taps until
        // that composition has installed its graph; otherwise getGraph() crashes.
        if (uiState !is UiState.Success) return
        activeOnlineTest = null
        activePortalPreview = null
        activeStudentDetailId = null
        navController.navigate(tab.route) {
            popUpTo(BottomTab.HOME.route) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    LaunchedEffect(pendingOpenTab, uiState) {
        if (uiState is UiState.Success &&
            pendingOpenTab == AppNotificationHelper.TAB_MESSAGES
        ) {
            navigateBottomTab(BottomTab.MESSAGES)
            onConsumeOpenTab()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        val isTopLevelTab = BottomTab.entries.any { it.route == currentRoute } &&
            activeOnlineTest == null &&
            activePortalPreview == null &&
            (useRail || activeStudentDetailId == null)

        val screenTitle = when {
            activeOnlineTest != null -> "Onlayn test: ${activeOnlineTest!!.first.title}"
            activePortalPreview != null -> "Ota-ona kabineti (ko'rib chiqish)"
            !useRail && activeStudentDetailId != null -> "O'quvchi shaxsiy profili"
            currentRoute == BottomTab.HOME.route -> "TA'LIM NAZORATI"
            currentRoute == BottomTab.PROFILE.route -> "O'quvchilar va Profillar"
            currentRoute == BottomTab.RANKING.route -> "Umumiy Reyting"
            currentRoute == BottomTab.MESSAGES.route -> "Xabarlar"
            currentRoute == BottomTab.REPORT.route -> "Hisobotlar"
            else -> MenuDestination.entries.firstOrNull { it.route == currentRoute }?.titleUz ?: "TA'LIM NAZORATI"
        }

        val unreadCount = (uiState as? UiState.Success)?.data?.dashboard?.unreadNotifications ?: 0

        WinterFrostBackdrop(showSnow = true) {
            Scaffold(
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onBackground,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    TalimTopBar(
                        title = screenTitle,
                        isOnline = isOnline,
                        onBack = if (!isTopLevelTab) {
                            {
                                when {
                                    activeOnlineTest != null -> activeOnlineTest = null
                                    activePortalPreview != null -> activePortalPreview = null
                                    !useRail && activeStudentDetailId != null -> activeStudentDetailId = null
                                    else -> navController.popBackStack()
                                }
                            }
                        } else null
                    )
                },
                bottomBar = {
                    if (!useRail && activeOnlineTest == null && uiState is UiState.Success && activePortalPreview == null && activeStudentDetailId == null) {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                            contentColor = MaterialTheme.colorScheme.onSurface
                        ) {
                            BottomTab.entries.forEach { tab ->
                                val selected = currentRoute == tab.route
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateBottomTab(tab) },
                                    icon = {
                                        if (tab == BottomTab.MESSAGES && unreadCount > 0) {
                                            BadgedBox(badge = { Badge { Text(unreadCount.toString()) } }) {
                                                Icon(tab.icon, contentDescription = tab.labelUz)
                                            }
                                        } else {
                                            Icon(tab.icon, contentDescription = tab.labelUz)
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = tab.labelUz,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    modifier = Modifier.testTag("bottom_${tab.route}")
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    if (useRail && activeOnlineTest == null && uiState is UiState.Success && activePortalPreview == null && activeStudentDetailId == null) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                            contentColor = MaterialTheme.colorScheme.onSurface
                        ) {
                            BottomTab.entries.forEach { tab ->
                                NavigationRailItem(
                                    selected = currentRoute == tab.route,
                                    onClick = { navigateBottomTab(tab) },
                                    icon = {
                                        if (tab == BottomTab.MESSAGES && unreadCount > 0) {
                                            BadgedBox(badge = { Badge { Text(unreadCount.toString()) } }) {
                                                Icon(tab.icon, contentDescription = tab.labelUz)
                                            }
                                        } else {
                                            Icon(tab.icon, contentDescription = tab.labelUz)
                                        }
                                    },
                                    label = { Text(tab.labelUz) }
                                )
                            }
                        }
                    }

                    Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                        when (val state = uiState) {
                            is UiState.Loading -> {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        CircularProgressIndicator()
                                        Spacer(Modifier.height(10.dp))
                                        Text("Ma'lumotlar yuklanmoqda...", style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }

                            is UiState.Error -> {
                                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Text(state.message, color = MaterialTheme.colorScheme.error)
                                        Button(
                                            onClick = { viewModel.initializeSession() },
                                            modifier = Modifier.testTag("session_retry_button")
                                        ) {
                                            Text("Qayta urinish")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                GoogleAuthHelper.signOut(
                                                    credentialManager = credentialManager,
                                                    scope = scope,
                                                    onBeforeSignOut = { prefs.clearAllRoleSessions() }
                                                )
                                            },
                                            modifier = Modifier.testTag("session_error_signout_button")
                                        ) {
                                            Text("Kirish sahifasiga qaytish")
                                        }
                                    }
                                }
                            }

                            is UiState.Success -> {
                                val data = state.data
                                val activeOverlayMode = when {
                                    activeOnlineTest != null -> 1
                                    activePortalPreview != null -> 3
                                    !useRail && activeStudentDetailId != null -> 2
                                    else -> 0
                                }

                                AnimatedContent(
                                    targetState = activeOverlayMode,
                                    transitionSpec = {
                                        (fadeIn(tween(200)) + slideInHorizontally(tween(220)) { it / 12 }) togetherWith
                                            (fadeOut(tween(160)) + slideOutHorizontally(tween(180)) { -it / 16 })
                                    },
                                    label = "overlay_transition"
                                ) { mode ->
                                    when (mode) {
                                        1 -> {
                                            val pair = activeOnlineTest
                                            if (pair != null) {
                                                val (test, student) = pair
                                                BackHandler { activeOnlineTest = null }
                                                OnlineTestRunnerScreen(
                                                    test = test,
                                                    student = student,
                                                    onSubmit = { attemptKey, answers ->
                                                        viewModel.submitTestAttempt(
                                                            attemptKey = attemptKey,
                                                            test = test,
                                                            student = student,
                                                            mode = TestMode.ONLAYN,
                                                            answers = answers
                                                        )
                                                        activeOnlineTest = null
                                                    }
                                                )
                                            }
                                        }

                                        3 -> {
                                            val previewTarget = activePortalPreview
                                            BackHandler { activePortalPreview = null }
                                            if (previewTarget != null) {
                                                val previewSnapshot = remember(data, previewTarget.student.id) {
                                                    buildPreviewPortalSnapshot(data, previewTarget)
                                                }
                                                ParentPortalContent(
                                                    snapshot = previewSnapshot,
                                                    isPreviewMode = true
                                                )
                                            }
                                        }

                                        2 -> {
                                            val analytics = data.studentAnalytics.firstOrNull { it.student.id == activeStudentDetailId }
                                            BackHandler { activeStudentDetailId = null }
                                            if (analytics != null) {
                                                StudentDetailScreen(
                                                    analytics = analytics,
                                                    data = data,
                                                    onDelete = { id ->
                                                        viewModel.deleteStudent(id)
                                                        activeStudentDetailId = null
                                                    },
                                                    onRegeneratePortalCode = viewModel::regenerateStudentPortalCredentials,
                                                    onPreviewParentPortal = { targetAnalytics ->
                                                        activePortalPreview = targetAnalytics
                                                    },
                                                    onBuildInviteText = { st ->
                                                        viewModel.buildParentInviteText(st, data.center.name)
                                                    },
                                                    onShowMessage = viewModel::showMessage
                                                )
                                            } else {
                                                activeStudentDetailId = null
                                            }
                                        }

                                        else -> {
                                            NavHost(
                                                navController = navController,
                                                startDestination = BottomTab.HOME.route,
                                                enterTransition = {
                                                    fadeIn(tween(220)) + slideInHorizontally(tween(240)) { it / 14 }
                                                },
                                                exitTransition = {
                                                    fadeOut(tween(160)) + slideOutHorizontally(tween(180)) { -it / 18 }
                                                },
                                                popEnterTransition = {
                                                    fadeIn(tween(220)) + slideInHorizontally(tween(240)) { -it / 14 }
                                                },
                                                popExitTransition = {
                                                    fadeOut(tween(160)) + slideOutHorizontally(tween(180)) { it / 14 }
                                                }
                                            ) {
                                                composable(BottomTab.HOME.route) {
                                                    DashboardScreen(
                                                        data = data,
                                                        onNavigateMenu = ::navigateToMenu
                                                    )
                                                }
                                                composable(BottomTab.PROFILE.route) {
                                                    if (useRail) {
                                                        // Canonical List-Detail on Tablet / Expanded widths (600dp+)
                                                        val selectedAnalytics = data.studentAnalytics.firstOrNull {
                                                            it.student.id == activeStudentDetailId
                                                        } ?: data.studentAnalytics.firstOrNull()
                                                        Row(modifier = Modifier.fillMaxSize()) {
                                                            Box(modifier = Modifier.weight(0.45f).fillMaxHeight()) {
                                                                StudentsScreen(
                                                                    data = data,
                                                                    onOpenStudentDetail = { id -> activeStudentDetailId = id },
                                                                    onSaveStudent = { ex, name, phone, pPhone, grp, subj, date, fee, disc, login, code ->
                                                                        viewModel.saveStudent(ex, name, phone, pPhone, grp, subj, date, fee, disc, login, code)
                                                                    }
                                                                )
                                                            }
                                                            Box(modifier = Modifier.weight(0.55f).fillMaxHeight()) {
                                                                if (selectedAnalytics != null) {
                                                                    StudentDetailScreen(
                                                                        analytics = selectedAnalytics,
                                                                        data = data,
                                                                        onDelete = { id ->
                                                                            viewModel.deleteStudent(id)
                                                                            if (activeStudentDetailId == id) activeStudentDetailId = null
                                                                        },
                                                                        onRegeneratePortalCode = viewModel::regenerateStudentPortalCredentials,
                                                                        onPreviewParentPortal = { targetAnalytics ->
                                                                            activePortalPreview = targetAnalytics
                                                                        },
                                                                        onBuildInviteText = { st ->
                                                                            viewModel.buildParentInviteText(st, data.center.name)
                                                                        },
                                                                        onShowMessage = viewModel::showMessage
                                                                    )
                                                                } else {
                                                                    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                                                                        EmptyStateCard(
                                                                            title = "O'quvchini tanlang",
                                                                            subtitle = "Profil tafsilotlarini ko'rish uchun chap ro'yxatdan o'quvchi tanlang."
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    } else {
                                                        StudentsScreen(
                                                            data = data,
                                                            onOpenStudentDetail = { id -> activeStudentDetailId = id },
                                                            onSaveStudent = { ex, name, phone, pPhone, grp, subj, date, fee, disc, login, code ->
                                                                viewModel.saveStudent(ex, name, phone, pPhone, grp, subj, date, fee, disc, login, code)
                                                            }
                                                        )
                                                    }
                                                }
                                                composable(BottomTab.RANKING.route) {
                                                    RankingScreen(
                                                        data = data,
                                                        onOpenStudent = { id -> activeStudentDetailId = id }
                                                    )
                                                }
                                                composable(BottomTab.MESSAGES.route) {
                                                    NotificationsScreen(
                                                        data = data,
                                                        notificationSettings = notificationSettings,
                                                        hasSystemPermission = hasNotificationPermission,
                                                        onRequestPermission = onRequestNotificationPermission,
                                                        onMarkRead = viewModel::markNotificationRead,
                                                        onMarkAllRead = {
                                                            viewModel.markAllNotificationsRead()
                                                            AppNotificationHelper.cancelAll(context)
                                                        },
                                                        onSendTelegram = viewModel::sendManualTelegramAlert,
                                                        onGenerateDebtAlerts = viewModel::triggerDebtReminders,
                                                        onSendDailySummary = viewModel::triggerSmartDailySummary,
                                                        onSendTestNotification = {
                                                            if (!hasNotificationPermission) {
                                                                onRequestNotificationPermission()
                                                                viewModel.showMessage("Avval bildirishnomalarga ruxsat bering.")
                                                            } else {
                                                                AppNotificationHelper.showTestNotification(context)
                                                                viewModel.showMessage("Sinov bildirishnomasi yuborildi!")
                                                            }
                                                        }
                                                    )
                                                }
                                                composable(BottomTab.REPORT.route) {
                                                    ReportsScreen(
                                                        data = data,
                                                        onExportFile = { kind, asExcel ->
                                                            viewModel.exportReportFile(context, kind, asExcel)
                                                        }
                                                    )
                                                }
                                                composable(MenuDestination.ADMIN_PANEL.route) {
                                                    AdminPanelScreen(
                                                        data = data,
                                                        onSaveTeacher = viewModel::saveManagedTeacher,
                                                        onRegenerateTeacherCode = viewModel::regenerateTeacherCode,
                                                        onToggleTeacherActive = viewModel::toggleTeacherActive,
                                                        onDeleteTeacher = viewModel::deleteManagedTeacher,
                                                        onSendBroadcast = viewModel::sendAdminBroadcast,
                                                        onBuildInviteText = { teacher ->
                                                            viewModel.buildTeacherInviteText(teacher, data.center.name)
                                                        },
                                                        onUpdateAdminCode = viewModel::updateAdminCode,
                                                        onShowMessage = viewModel::showMessage
                                                    )
                                                }
                                                composable(MenuDestination.GROUPS.route) {
                                                    GroupsScreen(
                                                        data = data,
                                                        onSaveGroup = { grp, name, subj, tName, days, time, assignedT ->
                                                            viewModel.saveGroup(grp, name, subj, tName, days, time, assignedT)
                                                        }
                                                    )
                                                }
                                                composable(MenuDestination.ATTENDANCE.route) {
                                                    AttendanceScreen(
                                                        data = data,
                                                        onMarkAttendance = viewModel::markAttendance
                                                    )
                                                }
                                                composable(MenuDestination.HOMEWORK.route) {
                                                    HomeworkScreen(
                                                        data = data,
                                                        onSaveHomework = viewModel::saveHomework
                                                    )
                                                }
                                                composable(MenuDestination.TESTS.route) {
                                                    TestsScreen(
                                                        data = data,
                                                        lastAttempt = lastAttempt,
                                                        onClearLastAttempt = viewModel::clearLastAttempt,
                                                        onCreateTest = viewModel::createTest,
                                                        onImportFromFile = { uri, mime, cb ->
                                                            viewModel.importQuestionsFromFile(context, uri, mime, cb)
                                                        },
                                                        onStartOnlineTest = { test, student ->
                                                            activeOnlineTest = test to student
                                                        },
                                                        onOpenOmrScanner = { test ->
                                                            activeOmrTestId = test.id
                                                            viewModel.clearOmrScan()
                                                            navigateToMenu(MenuDestination.OMR)
                                                        },
                                                        onPrintOmrPdf = { test ->
                                                            viewModel.generateOmrSheetPdf(context, test)
                                                        }
                                                    )
                                                }
                                                composable(MenuDestination.OMR.route) {
                                                    OmrScannerScreen(
                                                        data = data,
                                                        initialTestId = activeOmrTestId,
                                                        scanResult = omrScanResult,
                                                        onScanBitmap = viewModel::scanOmrBitmap,
                                                        onClearScan = viewModel::clearOmrScan,
                                                        onConfirmSubmit = { attemptKey, test, student, answers, uncertain ->
                                                            viewModel.submitTestAttempt(
                                                                attemptKey = attemptKey,
                                                                test = test,
                                                                student = student,
                                                                mode = TestMode.QOGOZ_OMR,
                                                                answers = answers,
                                                                uncertainQuestions = uncertain
                                                            )
                                                        }
                                                    )
                                                }
                                                composable(MenuDestination.RASCH.route) {
                                                    RaschAnalysisScreen(
                                                        data = data,
                                                        onSelectTest = viewModel::selectRaschTest
                                                    )
                                                }
                                                composable(MenuDestination.PAYMENTS.route) {
                                                    PaymentsScreen(
                                                        data = data,
                                                        onRecordPayment = viewModel::recordPayment,
                                                        onTriggerDebtReminders = viewModel::triggerDebtReminders
                                                    )
                                                }
                                                composable(MenuDestination.SETTINGS.route) {
                                                    SettingsScreen(
                                                        data = data,
                                                        themeMode = themeMode,
                                                        telegramConfig = telegramConfig,
                                                        notificationSettings = notificationSettings,
                                                        hasSystemPermission = hasNotificationPermission,
                                                        conflicts = conflicts,
                                                        latestBackup = latestBackup,
                                                        onSelectThemeMode = viewModel::saveThemeMode,
                                                        onUpdateNotificationSettings = viewModel::updateNotificationSettings,
                                                        onRequestNotificationPermission = onRequestNotificationPermission,
                                                        onSendTestNotification = {
                                                            if (!hasNotificationPermission) {
                                                                onRequestNotificationPermission()
                                                                viewModel.showMessage("Avval bildirishnomalarga ruxsat bering.")
                                                            } else {
                                                                AppNotificationHelper.showTestNotification(context)
                                                                viewModel.showMessage("Sinov bildirishnomasi yuborildi!")
                                                            }
                                                        },
                                                        onSaveWeights = viewModel::updateSettingsWeights,
                                                        onAddTeacher = viewModel::addTeacher,
                                                        onSwitchCenter = viewModel::switchCenter,
                                                        onSaveTelegram = viewModel::saveTelegramSettings,
                                                        onCreateBackup = viewModel::createBackupNow,
                                                        onResolveConflict = viewModel::resolveConflict,
                                                        onSyncAllPortals = viewModel::syncAllStudentPortals,
                                                        onSignOut = {
                                                            GoogleAuthHelper.signOut(
                                                                credentialManager = credentialManager,
                                                                scope = scope,
                                                                onBeforeSignOut = { prefs.clearAllRoleSessions() }
                                                            )
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun buildPreviewPortalSnapshot(
    data: SessionData,
    analytics: StudentAnalytics
): ParentPortalSnapshot {
    val st = analytics.student
    val stuAttempts = data.attempts.filter { it.studentId == st.id }.sortedByDescending { it.submittedAtEpoch }
    val stuAtt = data.attendance.filter { it.studentId == st.id }.sortedByDescending { it.date }
    val stuHw = data.homework.filter { it.studentId == st.id }.sortedByDescending { it.assignedDate }
    val stuPay = data.payments.filter { it.studentId == st.id }.sortedByDescending { it.paymentDate }
    val stuAlerts = data.notifications.filter { it.studentId == st.id || it.studentId.isBlank() }
        .sortedByDescending { it.createdAtEpoch }
    val teacherName = data.groups.firstOrNull { it.id == st.groupId }?.teacherName.orEmpty()
        .ifBlank { data.profile.displayName }

    return ParentPortalSnapshot(
        id = st.portalKey,
        centerId = data.center.id,
        centerName = data.center.name,
        studentId = st.id,
        studentName = st.fullName,
        groupName = st.groupName,
        subject = st.subject,
        teacherName = teacherName,
        enrolledDate = st.enrolledDate,
        portalLogin = st.portalLogin.ifBlank { "oldindan.korish" },
        parentPortalEnabled = data.center.parentPortalEnabled,
        overallRatingScore = analytics.overallRatingScore,
        averageTestPercent = analytics.averageTestPercent,
        attendancePercent = analytics.attendancePercent,
        homeworkCompletionPercent = analytics.homeworkCompletionPercent,
        averageReadinessScore = analytics.averageReadinessScore,
        raschTheta = analytics.raschTheta ?: 0.0,
        hasRaschTheta = analytics.raschTheta != null,
        raschLevelUz = analytics.raschLevelUz,
        presentCount = analytics.presentCount.toLong(),
        absentCount = analytics.absentCount.toLong(),
        lateCount = analytics.lateCount.toLong(),
        excusedCount = analytics.excusedCount.toLong(),
        currentMonthDue = analytics.currentMonthDue,
        currentMonthPaid = analytics.currentMonthPaid,
        currentMonthDebt = analytics.currentMonthDebt,
        testScoresHistory = stuAttempts.sortedBy { it.submittedAtEpoch }.takeLast(30).map { it.percentage },
        recentTestsJson = JSONArray(
            stuAttempts.take(12).map { a ->
                JSONObject().apply {
                    put("title", a.testTitle)
                    put("mode", a.modeEnum().labelUz)
                    put("correct", a.correctCount)
                    put("total", a.correctCount + a.wrongCount)
                    put("pct", a.percentage)
                    put("theta", a.raschTheta)
                    put("wrong", a.wrongQuestions.joinToString(", "))
                }
            }
        ).toString(),
        recentAttendanceJson = JSONArray(
            stuAtt.take(15).map { att ->
                JSONObject().apply {
                    put("date", att.date)
                    put("status", att.statusEnum().labelUz)
                    put("statusKey", att.status)
                    put("note", att.note)
                }
            }
        ).toString(),
        recentHomeworkJson = JSONArray(
            stuHw.take(12).map { hw ->
                JSONObject().apply {
                    put("date", hw.assignedDate)
                    put("title", hw.title)
                    put("status", hw.statusEnum().labelUz)
                    put("statusKey", hw.completionStatus)
                    put("score", hw.readinessScore)
                    put("comment", hw.teacherComment)
                }
            }
        ).toString(),
        recentPaymentsJson = JSONArray(
            stuPay.take(12).map { p ->
                JSONObject().apply {
                    put("date", p.paymentDate)
                    put("month", p.monthKey)
                    put("amount", p.paidAmount)
                    put("debt", p.debtAmount)
                    put("type", p.typeEnum().labelUz)
                    put("note", p.note)
                }
            }
        ).toString(),
        recentAlertsJson = JSONArray(
            stuAlerts.take(10).map { n ->
                JSONObject().apply {
                    put("type", n.typeEnum().labelUz)
                    put("title", n.title)
                    put("message", n.message)
                }
            }
        ).toString()
    )
}


@Composable
private fun PremiumUpdateDialog(
    versionCode: Long,
    onLater: () -> Unit,
    onUpdate: () -> Unit
) {
    val transition = rememberInfiniteTransition(label = "updateGlow")
    val pulse by transition.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
        label = "pulse"
    )
    val rotation by transition.animateFloat(
        initialValue = -8f,
        targetValue = 8f,
        animationSpec = infiniteRepeatable(tween(1800), RepeatMode.Reverse),
        label = "rotation"
    )
    Dialog(
        onDismissRequest = onLater,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp),
            shape = RoundedCornerShape(30.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF101D3A)),
            elevation = CardDefaults.cardElevation(defaultElevation = 18.dp)
        ) {
            Column(
                modifier = Modifier
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xFF183E78), Color(0xFF101D3A), Color(0xFF172A50))
                        )
                    )
                    .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(118.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color(0xFF1769D2), Color(0xFF32B8E8), Color(0xFF725CFF))
                            ),
                            RoundedCornerShape(24.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text("✦       ✧       ✦", color = Color.White.copy(alpha = 0.8f))
                    Icon(
                        imageVector = Icons.Default.SystemUpdate,
                        contentDescription = "Yangilanish",
                        tint = Color.White,
                        modifier = Modifier.scale(pulse).rotate(rotation).height(58.dp)
                    )
                }
                Text(
                    text = "YANGI YANGILANISH!",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White
                )
                Text(
                    text = "TA'LIM NAZORATI uchun yangi versiya tayyor",
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color(0xFFDCEBFF)
                )
                Text(
                    text = "VERSIYA 1.0.$versionCode",
                    style = MaterialTheme.typography.labelLarge,
                    color = Color(0xFF71D7FF)
                )
                Text(
                    text = "Yangi imkoniyatlar va yaxshilanishlardan foydalanish uchun ilovani yangilang.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFCFDDF2)
                )
                Button(
                    onClick = onUpdate,
                    modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Icon(Icons.Default.SystemUpdate, contentDescription = null)
                    Spacer(Modifier.padding(horizontal = 4.dp))
                    Text("HOZIR YANGILASH")
                }
                OutlinedButton(
                    onClick = onLater,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Text("Keyinroq", color = Color.White)
                }
                Text(
                    text = "O‘rnatish Android tasdig‘i bilan yakunlanadi",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF9EB5D5)
                )
            }
        }
    }
}
