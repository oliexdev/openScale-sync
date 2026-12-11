/*
 *  Copyright (C) 2025  olie.xdev <olie.xdev@googlemail.com>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>
 *
 */
package com.health.openscale.sync.gui

import androidx.compose.runtime.produceState
import androidx.core.content.edit
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color.Companion.White
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.health.openscale.sync.BuildConfig
import com.health.openscale.sync.R
import com.health.openscale.sync.core.provider.OpenScaleDataProvider
import com.health.openscale.sync.core.provider.OpenScaleProvider
import com.health.openscale.sync.core.service.BackendRegistry
import com.health.openscale.sync.core.work.PeriodicSyncWorker
import com.health.openscale.sync.core.service.FullSyncStats
import com.health.openscale.sync.core.service.ServiceInterface
import com.health.openscale.sync.core.service.SyncResult
import com.health.openscale.sync.core.model.OpenScaleViewModel
import com.health.openscale.sync.core.utils.LogManager
import com.health.openscale.sync.gui.components.LocalSnackbar
import com.health.openscale.sync.gui.components.fullSyncMessage
import com.health.openscale.sync.gui.theme.OpenScaleSyncTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import timber.log.Timber.DebugTree
import timber.log.Timber.Forest.plant
import java.time.Instant
import java.util.Date
import kotlin.coroutines.cancellation.CancellationException


class MainActivity : AppCompatActivity() {
    private lateinit var navController : NavHostController
    private lateinit var openScaleService: OpenScaleProvider
    private lateinit var openScaleDataService: OpenScaleDataProvider
    private lateinit var syncServiceList : List<ServiceInterface>
    private val currentTitle = MutableLiveData<String>()
    private var snackbarHostStateRef: SnackbarHostState? = null

    private lateinit var saveLogLauncher: ActivityResultLauncher<Intent>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        plant(DebugTree())

        currentTitle.value = getString(R.string.title_overview)
        val sharedPreferences: SharedPreferences = getSharedPreferences(OpenScaleViewModel.SETTINGS_FILE, MODE_PRIVATE)

        LogManager.init(this, sharedPreferences)

        openScaleDataService = OpenScaleDataProvider(this, sharedPreferences)
        openScaleService = OpenScaleProvider(this, openScaleDataService, sharedPreferences)

        // Switching variants invalidates every id-keyed belief the backends hold about openScale.
        openScaleService.onVariantChanged = { packageName ->
            sharedPreferences.edit { putString(OpenScaleViewModel.PACKAGE_NAME, packageName) }
            syncServiceList.forEach { it.resetSyncState() }
            Timber.i("openScale variant switched to %s, sync state reset", packageName)
        }

        openScaleService.registerActivityResultLauncher(this)

        lifecycleScope.launch {
            openScaleService.init()
        }

        syncServiceList = BackendRegistry.create(applicationContext, sharedPreferences)

        for (syncService in syncServiceList) {
            syncService.registerActivityResultLauncher(this)
        }

            lifecycleScope.launch {
            // Before any backend touches openScale: which variant to read from is decided here.
            rescanOpenScale(sharedPreferences)
            for (syncService in syncServiceList) {
                syncService.openScaleService = openScaleService
                syncService.openScaleDataService = openScaleDataService
                if (syncService.viewModel().syncEnabled.value) {
                    // Before the first connect, or a backend at home just times out (Android 17).
                    syncService.requestLocalNetwork(atStartup = true)
                    syncService.init()
                }
            }
        }

        // Re-ensure the optional periodic background sync is scheduled (survives reinstalls/clears).
        if (sharedPreferences.getBoolean(PeriodicSyncWorker.PREF_KEY, false)) {
            PeriodicSyncWorker.schedule(applicationContext, true)
        }

        saveLogLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val uri = result.data?.data
                if (uri == null) {
                    lifecycleScope.launch {
                        snackbarHostStateRef?.showSnackbar(
                            message = getString(R.string.logging_export_failed),
                            duration = SnackbarDuration.Short
                        )
                    }
                    return@registerForActivityResult
                }

                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { output ->
                        LogManager.logFile(this).inputStream().use { input ->
                            input.copyTo(output)
                        }
                    } ?: error("No OutputStream")
                }.isSuccess

                lifecycleScope.launch {
                    snackbarHostStateRef?.showSnackbar(
                        message = if (ok) getString(R.string.log_saved_success)
                        else getString(R.string.logging_export_failed),
                        duration = SnackbarDuration.Short
                    )
                }
            } else {
                lifecycleScope.launch {
                    snackbarHostStateRef?.showSnackbar(
                        message = getString(R.string.log_saved_canceled),
                        duration = SnackbarDuration.Short
                    )
                }
            }
        }


        setContent {
            ComposeMainView(this)
        }
    }

    override fun onResume() {
        super.onResume()
        // openScale can be installed, updated or uninstalled while this app sits in the background —
        // most obviously right after the user tapped "Get openScale".
        // The first resume follows onCreate, which already started the scan.
        if (firstResume) {
            firstResume = false
            return
        }
        val sharedPreferences = getSharedPreferences(OpenScaleViewModel.SETTINGS_FILE, MODE_PRIVATE)
        lifecycleScope.launch { rescanOpenScale(sharedPreferences) }
    }

    private var firstResume = true

    override fun onDestroy() {
        super.onDestroy()
        // A recreated activity builds its own backends, so these connections are not reused.
        // lifecycleScope is already cancelled here, hence a scope of its own.
        if (::syncServiceList.isInitialized) {
            val services = syncServiceList
            CoroutineScope(Dispatchers.IO).launch { services.forEach { runCatching { it.close() } } }
        }
    }

    /**
     * Settle which openScale this app syncs with. Discovery runs every time; the stored choice only
     * decides the outcome for as long as that variant is still installed, so a pick survives
     * restarts while an uninstall (or a first-ever install) is picked up on its own.
     */
    private suspend fun rescanOpenScale(sharedPreferences: SharedPreferences) {
        // Off the main thread: every installed variant is queried through its ContentProvider, and
        // a variant that is not running is cold-started by the system first — seconds on a slow
        // device, which on the main thread was an ANR on every app start and resume.
        val installed = withContext(Dispatchers.IO) {
            OpenScaleProvider.installedVariants(this@MainActivity, sharedPreferences)
        }
        val stored = sharedPreferences.getString(OpenScaleViewModel.PACKAGE_NAME, null)
        val resolved = OpenScaleProvider.resolveVariant(installed, stored)

        if (resolved != stored) {
            Timber.i("openScale variant resolved to %s (was %s)", resolved, stored)
        }
        sharedPreferences.edit {
            putString(OpenScaleViewModel.PACKAGE_NAME, resolved ?: "null")
        }
        openScaleService.setVariants(installed)
        // The grant is named after the variant, so it can only be checked once that is settled.
        openScaleService.checkPermissionGranted()
    }


    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ComposeMainView(activity: ComponentActivity) {
        val snackbarHostState = remember { SnackbarHostState() }
        val drawerState = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()

        snackbarHostStateRef = snackbarHostState

        DisposableEffect(snackbarHostState) {
            snackbarHostStateRef = snackbarHostState
            onDispose { snackbarHostStateRef = null }
        }
        // The "openScale too old" warning is shown by VersionWarningBanner (apiVersion gate).

        OpenScaleSyncTheme {
            CompositionLocalProvider(
                LocalSnackbar provides { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
            ) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = { NavigationDrawerSheet(drawerState, scope) }
            ) {
                Scaffold(
                    topBar = {
                        val title by currentTitle.observeAsState()
                        val service = title?.let { t -> syncServiceList.firstOrNull { it.viewModel().getName() == t } }
                        TopAppBar(
                            title = {
                                if (service != null) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            painter = painterResource(service.viewModel().getIcon()),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(24.dp)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(text = service.viewModel().getName())
                                    }
                                } else {
                                    Text(text = title.toString())
                                }
                            },
                            navigationIcon = {
                                if (title == getString(R.string.title_overview)) {
                                    IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                        Icon(
                                            imageVector = Icons.Filled.Menu,
                                            contentDescription = "Menu"
                                        )
                                    }
                                } else {
                                    IconButton(onClick = { scope.launch { navController.navigateUp() } }) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = "Back"
                                        )
                                    }
                                }
                                             },
                            actions = {
                                if (service != null) {
                                    Switch(
                                        checked = service.viewModel().syncEnabled.value,
                                        onCheckedChange = {
                                            service.viewModel().setSyncEnabled(it)
                                            if (it) scope.launch {
                                                service.requestLocalNetwork()
                                                service.init()
                                            }
                                        },
                                        modifier = Modifier.padding(end = 8.dp)
                                    )
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.background
                            )
                        )
                    },
                    snackbarHost = { SnackbarHost(snackbarHostState) { snackbarData ->
                            Snackbar(
                                modifier = Modifier.padding(8.dp), // Padding around the snackbar.
                                shape = RoundedCornerShape(8.dp), // Rounded corners for the snackbar.
                                containerColor = MaterialTheme.colorScheme.primary, // Custom background color.
                                contentColor = White,    // Custom text and icon color.
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Filled.Info,
                                        contentDescription = "openScale sync",
                                        tint = LocalContentColor.current // Uses the contentColor from Snackbar.
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(snackbarData.visuals.message)
                                }
                            }
                        }
                    }
                ){ paddingValues -> // Get the padding values from the Scaffold
                    Surface(
                        modifier = Modifier
                            .padding(paddingValues)
                            .fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        navController = rememberNavController()
                        NavHost(navController = navController, startDestination = "overview") {
                            composable("overview") {
                                HomeScreen(activity)
                                currentTitle.value = stringResource(id = R.string.title_overview)
                            }
                            for (syncService in syncServiceList) {
                                composable(
                                    syncService.viewModel().getName()
                                ) {
                                    syncService.ComposeSettings(activity)
                                    currentTitle.value = syncService.viewModel().getName()
                                }
                                syncService.navController = navController
                            }
                            composable("about") {
                                AboutScreen()
                                currentTitle.value = stringResource(id = R.string.title_about)
                            }
                        }
                    }
                }
            }
            }
        }
    }

    @Composable
    fun HomeScreen(activity: ComponentActivity) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
            ) {
                VersionWarningBanner()

                // Source: openScale connection + user selector
                openScaleService.ComposeSettings(activity)

                Spacer(Modifier.height(8.dp))
                OverallStatusBanner()
                Spacer(Modifier.height(16.dp))

                Text(
                    stringResource(R.string.dashboard_services_header),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                syncServiceList.forEach { SyncServiceStatusRow(it) }
            }
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                GlobalSyncButton()
            }
        }
    }

    /** Warns when the installed openScale is too old for this sync app (hard version gate). */
    @Composable
    fun VersionWarningBanner() {
        val unsupported = remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            unsupported.value = withContext(Dispatchers.IO) {
                runCatching { openScaleDataService.isVersionTooOld() }.getOrDefault(false)
            }
        }
        if (unsupported.value) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        stringResource(
                            R.string.open_scale_version_unsupported_banner,
                            OpenScaleDataProvider.MIN_OPENSCALE_VERSION_NAME
                        ),
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }

    /**
     * Single-glance answer to "is my data flowing?".
     *
     * With nothing enabled this is not a status but the app's zero state — the one moment where the
     * screen has to say what to do next, so it gets a card and a sentence rather than the quietest
     * grey line on the page. The other two are confirmations of an running setup and stay compact.
     */
    @Composable
    fun OverallStatusBanner() {
        val enabled = syncServiceList.filter { it.viewModel().syncEnabled.value }
        val pending = enabled.sumOf { it.pendingRetryCount() }

        if (enabled.isEmpty()) {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            stringResource(R.string.dashboard_status_no_service),
                            style = MaterialTheme.typography.titleMedium
                        )
                        // The list is right below, so point at it instead of adding a second button
                        // next to the (correctly) disabled sync one.
                        Text(
                            stringResource(R.string.dashboard_status_no_service_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            return
        }

        // Pending is not a failure — the next sync replays it — so it stays clear of the error
        // colour that a genuinely broken backend uses in its own row.
        val (text, color, icon) = if (pending > 0)
            Triple(
                pluralStringResource(R.plurals.dashboard_status_pending, pending, pending),
                MaterialTheme.colorScheme.tertiary,
                Icons.Filled.Schedule
            )
        else
            Triple(
                stringResource(R.string.dashboard_status_all_synced),
                MaterialTheme.colorScheme.primary,
                Icons.Filled.CheckCircle
            )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.titleMedium, color = color)
        }
    }

    /** One status row per backend. Tap → opens that service's detail screen. */
    @Composable
    fun SyncServiceStatusRow(syncService: ServiceInterface) {
        val vm = syncService.viewModel()
        val enabled = vm.syncEnabled.value
        val lastSync by vm.lastSync.observeAsState()
        val errorMessage by vm.errorMessage.observeAsState()
        val pending = syncService.pendingRetryCount()
        val canOpen = openScaleService.viewModel().allPermissionsGranted.value &&
                openScaleService.viewModel().connectAvailable.value

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            onClick = { if (canOpen) navController.navigate(vm.getName()) },
            enabled = canOpen
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(id = vm.getIcon()),
                    contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        vm.getName(),
                        style = MaterialTheme.typography.titleMedium,
                        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val (statusText, statusColor) = when {
                        !enabled ->
                            stringResource(R.string.service_status_off) to MaterialTheme.colorScheme.onSurfaceVariant
                        pending > 0 ->
                            pluralStringResource(R.plurals.service_status_pending, pending, pending) to MaterialTheme.colorScheme.error
                        !errorMessage.isNullOrEmpty() ->
                            stringResource(R.string.service_status_error) to MaterialTheme.colorScheme.error
                        lastSync != null && lastSync?.toEpochMilli() != 0L -> {
                            val dateFormat = DateFormat.getDateFormat(applicationContext)
                            val timeFormat = DateFormat.getTimeFormat(applicationContext)
                            val ts = dateFormat.format(Date.from(lastSync)) + " " + timeFormat.format(Date.from(lastSync))
                            stringResource(R.string.sync_status_on, ts) to MaterialTheme.colorScheme.primary
                        }
                        else ->
                            stringResource(R.string.sync_status_never) to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    // When enabled, lead the status with whose data this backend syncs (all users vs the
                    // selected user) — hidden while off. The single-user name needs the openScale provider
                    // (READ_WRITE_DATA), so resolve it guarded/memoized: a missing permission yields null.
                    val allUsersLabel = stringResource(R.string.sync_scope_all_users)
                    val selectedUserId = vm.selectedUserId.value
                    val resolvedUser by produceState<String?>(null, canOpen, selectedUserId) {
                        value = if (!canOpen) null
                        else withContext(Dispatchers.IO) {
                            runCatching {
                                openScaleDataService.getUsers().firstOrNull { it.id == selectedUserId }?.username
                            }.getOrNull()
                        }
                    }
                    val scope = when {
                        !enabled -> null
                        syncService.isMultiUser -> allUsersLabel
                        else -> resolvedUser
                    }
                    Text(
                        (scope?.let { "$it · " } ?: "") + statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = statusColor
                    )
                }
                Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    /** One global full-sync action instead of a FAB per card. */
    @Composable
    fun GlobalSyncButton() {
        var running by remember { mutableStateOf(false) }
        val showMessage = LocalSnackbar.current
        val canSync = syncServiceList.any { it.viewModel().syncEnabled.value } &&
                openScaleService.viewModel().connectAvailable.value

        Button(
            onClick = {
                if (!running) {
                    running = true
                    lifecycleScope.launch {
                        // Multi-user backends sync all users; single-user backends only their selected user.
                        var allMeasurements = runCatching {
                            withContext(Dispatchers.IO) {
                                openScaleDataService.getUsers().flatMap { openScaleDataService.getMeasurements(it) }
                            }
                        }.getOrElse { e ->
                            if (e is CancellationException) throw e
                            Timber.e(e, "global sync: cannot read openScale -> aborting")
                            running = false
                            showMessage(getString(R.string.sync_service_openscale_unavailable))
                            return@launch
                        }
                        var stats = FullSyncStats()
                        val enabled = syncServiceList.filter { it.viewModel().syncEnabled.value }
                        val failures = HashMap<ServiceInterface, SyncResult.Failure>()
                        // Phase 1, inbound for every backend before any export: each backend then
                        // gets what any other one imported in this same run, whatever their order,
                        // and whatever came from a backend is known as the source's before anything
                        // is exported to it.
                        for (service in enabled.filter { it.importEnabled() }) {
                            val userId = if (service.isMultiUser) -1 else service.viewModel().selectedUserId.value
                            when (val r = service.runInbound(userId)) {
                                is SyncResult.Failure -> failures[service] = r
                                is SyncResult.Success -> {
                                    stats += FullSyncStats(imported = r.data)
                                    Timber.d(
                                        "%s: imported %d new and enriched %d existing measurement(s)",
                                        service.viewModel().getName(), r.data.imported, r.data.updated
                                    )
                                }
                            }
                        }
                        // A failed re-read keeps the older list: it only lacks the new measurements,
                        // none of which a ledger knows yet, so reconcile cannot take them as deleted.
                        if (stats.imported.total > 0) allMeasurements = runCatching {
                            withContext(Dispatchers.IO) {
                                openScaleDataService.getUsers().flatMap { openScaleDataService.getMeasurements(it) }
                            }
                        }.getOrElse { e -> if (e is CancellationException) throw e; allMeasurements }
                        // Phase 2, outbound: reconcile (not just push) — heals missed inserts/updates
                        // AND deletes via the ledger. A backend whose import failed is left for the
                        // next run rather than exported to half-synced.
                        for (service in enabled.filter { it.exportEnabled() && it !in failures }) {
                            val measurements = if (service.isMultiUser) allMeasurements
                                else allMeasurements.filter { it.userId == service.viewModel().selectedUserId.value }
                            // Manual full sync → force, so a receiver that lost data gets everything back.
                            // Guarded like runFullSync(): a throwing backend must not take the
                            // click handler (and with it the app) down (issues #34/#35).
                            val r = try {
                                service.reconcile(measurements, force = true)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
                            }
                            when (r) {
                                is SyncResult.Success -> stats += FullSyncStats(exported = r.data)
                                is SyncResult.Failure -> failures[service] = r
                            }
                        }
                        for (service in enabled) {
                            failures[service]?.let { service.setErrorMessage(it) }
                                ?: service.viewModel().setLastSync(Instant.now())
                        }
                        val anyFailure = failures.isNotEmpty()
                        running = false
                        // Report what the backends acknowledged, not how many measurements openScale
                        // holds — and never claim success when a backend failed.
                        showMessage(
                            if (anyFailure) getString(R.string.sync_service_full_failed_info)
                            else fullSyncMessage(resources, stats)
                        )
                    }
                }
            },
            enabled = canSync && !running,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), color = MaterialTheme.colorScheme.onPrimary)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.sync_service_syncing_text))
            } else {
                Icon(imageVector = Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.dashboard_sync_all_button))
            }
        }
    }

    @Composable
    fun AboutScreen() {
        Column {
            Image(
                painter = painterResource(id = R.drawable.ic_launcher_openscale_sync_foreground),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(top = 16.dp)
                    .size(96.dp)
            )
            Column (
                modifier = Modifier.padding(16.dp)
            ) {
                Text("openScale sync", style = MaterialTheme.typography.titleMedium)
                Text(BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")", style = MaterialTheme.typography.bodyMedium)
            }
            Column (
                modifier = Modifier.padding(16.dp)
            ) {
                Text(stringResource(R.string.about_title_maintainer), style = MaterialTheme.typography.titleMedium)
                Text("olie.xdev <olie.xdev@googlemail.com>", style = MaterialTheme.typography.bodyMedium)
            }
            Column (
                modifier = Modifier.padding(16.dp)
            ) {
                Text(stringResource(R.string.about_title_website), style = MaterialTheme.typography.titleMedium)
                val annotatedString = buildAnnotatedString {
                    val linkText = "https://github.com/oliexdev/openScale-sync"
                    withStyle(
                        SpanStyle(
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 16.sp,
                            textDecoration = TextDecoration.Underline
                        )
                    ) {
                        append(linkText)
                    }
                    addLink(LinkAnnotation.Url(linkText), 0, linkText.length)
                }

                Text(annotatedString, style = MaterialTheme.typography.bodyMedium)
            }
            Column (
                modifier = Modifier.padding(16.dp)
            ) {
                Text(stringResource(id = R.string.about_title_license), style = MaterialTheme.typography.titleMedium)
                Text("GPLv3", style = MaterialTheme.typography.bodyMedium)
            }

            BackgroundSyncCard()

            LoggingCard()
        }
    }

    /** Optional periodic background sync toggle (off by default). Schedules PeriodicSyncWorker. */
    @Composable
    fun BackgroundSyncCard() {
        val ctx = this@MainActivity
        val prefs = getSharedPreferences(OpenScaleViewModel.SETTINGS_FILE, MODE_PRIVATE)
        val enabled = remember { mutableStateOf(prefs.getBoolean(PeriodicSyncWorker.PREF_KEY, false)) }

        Card(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(id = R.string.background_sync_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(id = R.string.background_sync_label))
                    Spacer(Modifier.weight(1f))
                    Switch(
                        checked = enabled.value,
                        onCheckedChange = { checked ->
                            enabled.value = checked
                            prefs.edit { putBoolean(PeriodicSyncWorker.PREF_KEY, checked) }
                            PeriodicSyncWorker.schedule(ctx, checked)
                        }
                    )
                }
                Text(
                    stringResource(id = R.string.background_sync_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    @Composable
    fun LoggingCard() {
        val ctx = this@MainActivity
        val prefs = getSharedPreferences(OpenScaleViewModel.SETTINGS_FILE, MODE_PRIVATE)
        val scope = rememberCoroutineScope()

        val loggingEnabled = remember { mutableStateOf(LogManager.isEnabled(prefs)) }
        val hasFile = remember { mutableStateOf(LogManager.hasLogFile(ctx)) }

        LaunchedEffect(loggingEnabled.value) {
            hasFile.value = LogManager.hasLogFile(ctx)
        }

        Card(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(id = R.string.logging_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.padding(top = 12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(id = R.string.logging_enabled_label))
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = loggingEnabled.value,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    LogManager.clearLog(ctx)
                                    scope.launch {
                                        snackbarHostStateRef?.showSnackbar(
                                            message = ctx.getString(R.string.log_new_file_created),
                                            duration = SnackbarDuration.Short
                                        )
                                    }
                                }
                                LogManager.setEnabled(ctx, prefs, checked)
                                loggingEnabled.value = checked
                                hasFile.value = LogManager.hasLogFile(ctx)
                            }
                        )
                    }

                    Spacer(Modifier.weight(1f))

                    FilledTonalButton(
                        enabled = hasFile.value,
                        onClick = {
                            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TITLE, "openscale_sync_log.txt")
                            }
                            ctx.saveLogLauncher.launch(intent)
                        }
                    ) {
                        Text(stringResource(id = R.string.logging_export_button))
                    }
                }
            }
        }
    }


    @Composable
    fun NavigationDrawerSheet(drawerState : DrawerState, scope : CoroutineScope) {
        ModalDrawerSheet(
            drawerContainerColor = MaterialTheme.colorScheme.background
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.primary)
                    .padding(8.dp)
                    .fillMaxWidth()
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_launcher_openscale_sync_foreground),
                    contentDescription = "openScale sync",
                    modifier = Modifier.size(64.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = "openScale sync", color = MaterialTheme.colorScheme.onPrimary)
            }

            val current by currentTitle.observeAsState()
            val overviewTitle = stringResource(id = R.string.title_overview)
            val aboutTitle = stringResource(id = R.string.title_about)

            NavigationDrawerItem(
                label = { Text(overviewTitle) },
                icon = {
                    Icon(
                        imageVector = Icons.Filled.Home,
                        contentDescription = null
                    )
                },
                selected = current == overviewTitle,
                onClick = {
                    scope.launch { drawerState.close() }
                    navController.navigate("overview")
                }
            )

            for (syncService in syncServiceList) {
                val name = syncService.viewModel().getName()
                NavigationDrawerItem(
                    label = { Text(name) },
                    icon = {
                        Icon(
                            painter = painterResource(id = syncService.viewModel().getIcon()),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp)
                        )
                    },
                    selected = current == name,
                    onClick = {
                        scope.launch { drawerState.close() }
                        navController.navigate(name)
                    }
                )
            }

            HorizontalDivider()

            NavigationDrawerItem(
                label = { Text(stringResource(id = R.string.title_about)) },
                icon = {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_about),
                        contentDescription = null
                    )
                },
                selected = current == aboutTitle,
                onClick = {
                    scope.launch { drawerState.close() }
                    navController.navigate("about")
                }
            )
        }
    }

}

