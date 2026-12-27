package com.rama.mako.managers

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.View.generateViewId
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.rama.mako.R
import com.rama.bohio.R as BohioR
import com.rama.bohio.util.Dimens.spToPx
import com.rama.mako.activities.SettingsActivity
import java.util.Locale
import kotlin.math.ceil
import java.util.concurrent.ConcurrentHashMap
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import com.rama.bohio.managers.FontManager
import com.rama.bohio.managers.ThemeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppListManager(
    private val context: Context,
    private val recyclerView: RecyclerView,
    private val appsProvider: AppsProvider,
    private val onAppLaunched: (() -> Unit)? = null
) {
    var onGroupExpanded: (() -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private data class ScoredApp(
        val app: AppsProvider.AppEntry,
        val score: Int,
        val normalizedName: String,
        val strength: AppSearch.Strength
    )

    private data class GroupMatch(
        val groupId: String,
        val label: String,
        val bestScore: Int,
        val apps: List<ScoredApp>
    )

    private class SearchCaches {
        // Keyed by entry: apps of one package (Phone and Contacts on LG) share their key.
        val names = ConcurrentHashMap<AppsProvider.AppEntry, String>()
        val texts = ConcurrentHashMap<AppsProvider.AppEntry, AppSearch.Text>()
        val packages = ConcurrentHashMap<String, AppSearch.Text>()
    }

    private class FilterResult(
        val items: List<ListItem>,
        val matchCount: Int,
        val only: ScoredApp?
    )

    private val prefs = PrefsManager.getInstance(context)

    private fun readBindPrefs(): BindPrefs {
        val palette = ThemeManager.paletteFor(prefs.getTheme(), context)
        return BindPrefs(
            iconSource = prefs.getIconSource(),
            iconPack = prefs.getIconPackPackage(),
            rtlRow = prefs.isRtlRowEnabled(),
            appFontSize = prefs.getAppFontSize(),
            groupFontSize = prefs.getGroupFontSize(),
            rowSpacing = prefs.getAppRowSpacing(),
            collapsibleGroups = prefs.hasCollapsibleGroups(),
            theme = prefs.getTheme(),
            textColor = palette.foreground,
            headerColor = palette.collapsible_header,
            typeface = FontManager.getTypeface(context, prefs.getFontStyle()),
            apiIndicators = prefs.hasApiIndicatorsVisible(),
            appSize = prefs.hasAppSizeVisible(),
        )
    }

    @Volatile
    private var bindPrefs = readBindPrefs()

    private fun refreshBindPrefs() {
        bindPrefs = readBindPrefs()
    }

    private val iconManager = IconManager(context, appsProvider)
    private val groupsManager = GroupsManager(context, appsProvider)
    private val items = mutableListOf<ListItem>()
    private val adapter = AppAdapter()
    private lateinit var layoutManager: GridLayoutManager
    @Volatile
    private var allAppsCache: List<AppsProvider.AppEntry> = emptyList()

    // Replaced (not cleared) when apps reload, so a stale background scorer keeps writing into
    // the old instance and can never poison the new caches with an outdated display name.
    @Volatile
    private var searchCaches = SearchCaches()
    private val filterRunner = LatestResultRunner<FilterResult>(scope, Dispatchers.Default)
    private var refreshJob: Job? = null
    private var activeSearchQuery: String = ""
    private var lastFilterQueryLength = 0
    private var scrollToTopPending = false

    var autoLaunchCandidate: AppsProvider.AppEntry? = null
        private set

    private companion object {
        private const val PACKAGE_SCORE_PENALTY = 2000
        private const val GROUP_SCORE_PENALTY = 4000
        private const val APP_SIZE_WARNING_BYTES = 200L * 1024 * 1024 // 200 MB
        private const val VIEW_TYPE_GROUP_HEADER = 1
        private const val VIEW_TYPE_APP = 2
        private const val VIEW_TYPE_EMPTY = 3
    }

    private var isMultiSelectMode = false
    private val selectedApps = mutableSetOf<String>()
    private var multiSelectBar: LinearLayout? = null
    private var selectedCountText: TextView? = null
    private var renameButton: FrameLayout? = null
    private var appSettingsButton: FrameLayout? = null
    private var appSettingsIcon: ImageView? = null

    fun setup() {
        configureRecyclerView()
        registerLauncherAppsCallback()
        updateAppsCache()
        // Collapsed groups need no app names, so do now what returning home does anyway.
        val collapsed = prefs.shouldCollapseGroupsOnHomeFocus() && collapseAllGroups()
        if (!collapsed) buildItems()
        setupMultiSelectBar()
    }

    fun handleBackPress(): Boolean {
        if (isMultiSelectMode) {
            exitMultiSelectMode()
            return true
        }
        return false
    }

    fun isInMultiSelectMode(): Boolean = isMultiSelectMode

    fun launchApp(app: AppsProvider.AppEntry) {
        if (!appsProvider.launch(app)) {
            Toast.makeText(
                context,
                context.getString(R.string.toast_unable_launch_app),
                Toast.LENGTH_SHORT
            ).show()
            refresh()
        } else {
            onAppLaunched?.invoke()
        }
    }

    fun firstSearchResult(): AppsProvider.AppEntry? {
        if (lastFilterQueryLength == 0) return null
        return items.filterIsInstance<ListItem.App>().firstOrNull()?.info
    }

    fun refresh(reloadApps: Boolean = true) {
        refreshBindPrefs()
        val columnCount = computeColumnCount()
        if (layoutManager.spanCount != columnCount) {
            layoutManager.spanCount = columnCount
        }
        recyclerView.layoutDirection =
            if (prefs.isRtlRowEnabled()) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        if (reloadApps) {
            updateAppsCache()
        }
        if (activeSearchQuery.isNotEmpty()) {
            filter(activeSearchQuery, sync = true)
        } else {
            buildItems()
        }
    }

    fun refreshAppsAsync(onComplete: (() -> Unit)? = null) {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val newApps = withContext(Dispatchers.IO) {
                fetchApps().onEach { it.label }
            }
            applyAppsCache(newApps)
            refresh(reloadApps = false)
            onComplete?.invoke()
        }
    }

    var isHomeVisible = false

    // Null when a package or shortcut changed since the last load.
    @Volatile
    private var loadedAppsKey: List<Any>? = null

    // Everything the loaded apps and the cached search names depend on that
    // launcherAppsCallback does not report.
    private fun currentAppsKey(): List<Any> = listOf(
        appsProvider.profileStates(),
        appsProvider.hasShortcutHostPermission(),
        prefs.hasAppShortcuts(),
        prefs.hasProfileIndicator(),
        prefs.getCustomNames()
    )

    fun refreshAppsIfStale() {
        if (currentAppsKey() != loadedAppsKey) refreshAppsAsync()
    }

    private fun onAppsChanged() {
        loadedAppsKey = null
        if (isHomeVisible) refreshAppsAsync()
    }

    private var isCallbackRegistered = false

    private val launcherAppsCallback = object : LauncherApps.Callback() {
        override fun onPackageAdded(packageName: String, user: UserHandle) {
            onAppsChanged()
        }

        override fun onPackageRemoved(packageName: String, user: UserHandle) {
            onAppsChanged()
        }

        override fun onPackageChanged(packageName: String, user: UserHandle) {
            onAppsChanged()
        }

        override fun onPackagesAvailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean
        ) {
            onAppsChanged()
        }

        override fun onPackagesUnavailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean
        ) {
            onAppsChanged()
        }

        override fun onShortcutsChanged(
            packageName: String,
            shortcuts: MutableList<ShortcutInfo>,
            user: UserHandle
        ) {
            // Pinned shortcuts are listed even when app shortcuts are off.
            if (prefs.hasAppShortcuts() || shortcuts.any { it.isPinned }) onAppsChanged()
        }
    }

    fun registerLauncherAppsCallback() {
        if (isCallbackRegistered) return
        runCatching {
            val launcherApps =
                context.applicationContext.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            launcherApps?.registerCallback(launcherAppsCallback, Handler(Looper.getMainLooper()))
            isCallbackRegistered = true
        }
    }

    fun unregisterLauncherAppsCallback() {
        if (!isCallbackRegistered) return
        runCatching {
            val launcherApps =
                context.applicationContext.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            launcherApps?.unregisterCallback(launcherAppsCallback)
            isCallbackRegistered = false
        }
    }

    fun destroy() {
        unregisterLauncherAppsCallback()
        scope.cancel()
    }

    fun collapseAllGroups(): Boolean {
        if (!prefs.hasGroupHeaders() || !prefs.hasCollapsibleGroups()) return false

        val expandedIds = getAllGroupIds().filter {
            prefs.isGroupExpanded(it) && !prefs.isGroupKeepExpanded(it)
        }
        if (expandedIds.isEmpty()) return false

        prefs.setGroupsExpanded(expandedIds.toSet(), false)
        refresh(reloadApps = false)
        return true
    }

    fun expandAllGroups(): Boolean {
        if (!prefs.hasGroupHeaders() || !prefs.hasCollapsibleGroups()) return false

        val collapsedIds = getAllGroupIds().filter { !prefs.isGroupExpanded(it) }
        if (collapsedIds.isEmpty()) return false

        prefs.setGroupsExpanded(collapsedIds.toSet(), true)
        refresh(reloadApps = false)
        return true
    }

    private fun getAllGroupIds(): List<String> {
        val knownGroupIds = groupsManager.getGroupIds()
        val appGroupIds = allAppsCache
            .map(prefs::getAppGroupId)
            .distinct()
        val unknownGroupIds = appGroupIds.filter { it !in knownGroupIds }
        return (knownGroupIds + unknownGroupIds)
            .distinct()
            .sortedWith(compareByDescending { prefs.isGroupKeepExpanded(it) })
    }

    private fun fetchApps(): List<AppsProvider.AppEntry> {
        // Set before loading, so a change that arrives meanwhile still counts as new.
        loadedAppsKey = currentAppsKey()
        return appsProvider.getAll(includeDynamicShortcuts = prefs.hasAppShortcuts())
    }

    private fun applyAppsCache(newApps: List<AppsProvider.AppEntry>) {
        allAppsCache = newApps
        searchCaches = SearchCaches()
        iconManager.setAppCount(newApps.size)
    }

    private fun updateAppsCache() {
        val apps = fetchApps()
        applyAppsCache(apps)
        // Read the names now, so that opening the list does not have to wait for them.
        scope.launch(Dispatchers.Default) { apps.forEach { it.label } }
    }

    private fun buildItems() {
        filterRunner.cancelPending()
        val allApps = allAppsCache

        // Map apps by groupId (NOT label)
        val groupedMap = allApps.groupBy(prefs::getAppGroupId)

        items.clear()

        getAllGroupIds().forEach { groupId ->

            val apps = groupedMap[groupId] ?: return@forEach

            val isVisible = prefs.isGroupVisible(groupId)
            if (!isVisible) return@forEach

            val label = prefs.getGroupLabel(groupId)

            // Header uses label only for display
            if (prefs.hasGroupHeaders()) {
                items.add(headerItem(groupId, label))
            }

            val isExpanded =
                !prefs.hasGroupHeaders() || !prefs.hasCollapsibleGroups() || prefs.isGroupKeepExpanded(
                    groupId
                ) || prefs.isGroupExpanded(groupId)
            if (!isExpanded) return@forEach

            apps.sortedBy { getSearchableName(it) }.forEach { items.add(appItem(it)) }
        }

        adapter.updateItems(arrangeItemsForColumns(items))
    }

    private fun getSearchableName(
        app: AppsProvider.AppEntry,
        caches: SearchCaches = searchCaches
    ): String = caches.names.getOrPut(app) {
        AppSearch.normalize(getDisplayName(app))
    }

    private fun getSearchText(
        app: AppsProvider.AppEntry,
        caches: SearchCaches = searchCaches
    ): AppSearch.Text = caches.texts.getOrPut(app) {
        AppSearch.prepare(getDisplayName(app))
    }

    private fun getSearchPackage(
        app: AppsProvider.AppEntry,
        caches: SearchCaches = searchCaches
    ): AppSearch.Text = caches.packages.getOrPut(app.packageName) {
        AppSearch.preparePackage(app.packageName)
    }

    private fun getDisplayName(app: AppsProvider.AppEntry): String {
        val baseName = prefs.getCustomName(app) ?: app.displayLabel
        return if (prefs.hasProfileIndicator() && app.isWorkProfile) {
            "[${app.profileInitial}] $baseName"
        } else {
            baseName
        }
    }

    private fun headerItem(groupId: String, title: String): ListItem.Header {
        val pinned = prefs.isGroupKeepExpanded(groupId)
        val collapsible = bindPrefs.collapsibleGroups && !pinned
        return ListItem.Header(
            id = groupId,
            title = title,
            expanded = pinned || (collapsible && prefs.isGroupExpanded(groupId)),
            pinned = pinned
        )
    }

    private fun appItem(app: AppsProvider.AppEntry): ListItem.App =
        ListItem.App(app, getDisplayName(app))

    fun filter(query: String, sync: Boolean = false, onApplied: (() -> Unit)? = null) {
        // Raw text, because an input method that turns "ca" into "câ" is still typing forward.
        val isDeleting = query.length < activeSearchQuery.length
        activeSearchQuery = query
        val searchQuery = AppSearch.prepare(query)
        val queryLength = searchQuery.compact.length
        val previousQueryLength = lastFilterQueryLength
        lastFilterQueryLength = queryLength
        autoLaunchCandidate = null
        filterRunner.cancelPending()

        if (queryLength == 0) {
            scrollToTopPending = false
            buildItems()
            onApplied?.invoke()
            return
        }

        if (previousQueryLength == 0) scrollToTopPending = true

        val allApps = allAppsCache
        val caches = searchCaches
        val apply: (FilterResult) -> Unit = { result ->
            val only = result.only
            if (!isMultiSelectMode &&
                only != null &&
                AppSearch.shouldAutoLaunch(
                    result.matchCount,
                    only.strength,
                    queryLength,
                    isDeleting
                )
            ) {
                autoLaunchCandidate = only.app
            }
            items.clear()
            items.addAll(result.items)
            adapter.updateItems(arrangeItemsForColumns(items))
            if (scrollToTopPending) {
                layoutManager.scrollToPosition(0)
                scrollToTopPending = false
            }
            onApplied?.invoke()
        }

        if (sync) {
            apply(computeFilterResult(searchQuery, allApps, caches))
        } else {
            filterRunner.run({ computeFilterResult(searchQuery, allApps, caches) }, apply)
        }
    }

    // Runs on a background thread when not sync: it must not touch views or `items`. It also
    // reads the volatile `allAppsCache` and `bindPrefs` live, so every change to them must be
    // followed by a rebuild that cancels the pending result.
    private fun computeFilterResult(
        searchQuery: AppSearch.Text,
        allApps: List<AppsProvider.AppEntry>,
        caches: SearchCaches
    ): FilterResult {
        val filteredItems = mutableListOf<ListItem>()
        val matchedGroups = mutableListOf<GroupMatch>()

        val groupedMap = allApps.groupBy(prefs::getAppGroupId)

        val allGroupIds = getAllGroupIds()
            .sortedBy { prefs.getGroupLabel(it).lowercase(Locale.ROOT) }

        allGroupIds.forEach { groupId ->

            val apps = groupedMap[groupId] ?: return@forEach

            if (!prefs.includeHiddenGroupsInSearch() && !prefs.isGroupVisible(groupId)) {
                return@forEach
            }

            val label = prefs.getGroupLabel(groupId)
            val groupLabelScore = AppSearch.scoreGroupLabel(AppSearch.prepare(label), searchQuery)

            val matchedApps = apps.mapNotNull { app ->
                val normalizedName = getSearchableName(app, caches)
                val nameMatch = AppSearch.scoreName(getSearchText(app, caches), searchQuery)

                if (nameMatch != null) {
                    ScoredApp(app, nameMatch.score, normalizedName, nameMatch.strength)
                } else {
                    val packageScore =
                        AppSearch.scorePackage(getSearchPackage(app, caches), searchQuery)
                    val score = packageScore?.let { it + PACKAGE_SCORE_PENALTY }
                        ?: groupLabelScore?.let { it + GROUP_SCORE_PENALTY }
                        ?: return@mapNotNull null
                    ScoredApp(app, score, normalizedName, AppSearch.Strength.WEAK)
                }
            }.sortedWith(
                compareBy<ScoredApp> { it.score }
                    .thenBy { it.normalizedName }
            )

            if (matchedApps.isEmpty()) return@forEach

            matchedGroups.add(
                GroupMatch(
                    groupId = groupId,
                    label = label,
                    bestScore = matchedApps.first().score,
                    apps = matchedApps
                )
            )
        }

        matchedGroups
            .sortedWith(
                compareBy<GroupMatch> { it.bestScore }
                    .thenBy { it.label.lowercase(Locale.ROOT) }
            )
            .forEach { group ->
                if (prefs.hasGroupHeaders()) {
                    filteredItems.add(headerItem(group.groupId, group.label))
                }
                group.apps.forEach { scoredApp ->
                    filteredItems.add(appItem(scoredApp.app))
                }
            }

        val matches = matchedGroups.flatMap { it.apps }
        return FilterResult(filteredItems, matches.size, matches.singleOrNull())
    }

    private fun openAppSettings(app: AppsProvider.AppEntry) {
        when (app) {
            is AppsProvider.ShortcutEntry -> {
                if (!app.isPinned) {
                    allAppsCache.filterIsInstance<AppsProvider.ActivityEntry>()
                        .firstOrNull {
                            it.packageName == app.packageName && it.userHandle == app.userHandle
                        }
                        ?.let { openAppSettings(it) }
                    return
                }

                AlertDialog.Builder(context)
                    .setTitle(R.string.h2_remove_shortcut)
                    .setMessage(getDisplayName(app))
                    .setPositiveButton(R.string.btn_remove_shortcut) { _, _ ->
                        if (!appsProvider.unpinShortcut(app)) {
                            Toast.makeText(
                                context,
                                R.string.toast_unable_remove_shortcut,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        refresh()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }

            is AppsProvider.ActivityEntry -> {
                // Apps living in another profile (e.g. the private space) must be opened
                // via LauncherApps with that profile's UserHandle, otherwise the system
                // resolves App Info (and therefore Uninstall) against the wrong user and
                // the private space app can't be found/uninstalled.
                if (appsProvider.openAppDetails(app)) return
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", app.packageName, null)
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                )
            }
        }
    }

    private fun handleIconClick(app: AppsProvider.AppEntry) {
        if (isMultiSelectMode) {
            toggleSelection(app)
            return
        }

        if (prefs.hasIconsOpenSettings()) {
            openAppSettings(app)
            return
        }

        launchApp(app)
    }

    // ThemeManager.applyTheme rebuilds its whole color map for every view, too slow for list rows.
    private fun applyTypeface(view: TextView) {
        bindPrefs.typeface?.let { view.typeface = it }
    }

    private fun renderAppInfo(view: View, app: AppsProvider.AppEntry) {
        val apiRow = view.findViewById<LinearLayout>(R.id.api)
        val minApiText = view.findViewById<TextView>(R.id.min_api)
        val apiSeparator = view.findViewById<TextView>(R.id.api_separator)
        val targetApiText = view.findViewById<TextView>(R.id.target_api)
        val appSizeText = view.findViewById<TextView>(R.id.app_size)

        val minSdk: Int
        val targetSdk: Int
        when (app) {
            is AppsProvider.ActivityEntry -> {
                minSdk = app.minSdkVersion
                targetSdk = app.targetSdkVersion
            }

            is AppsProvider.ShortcutEntry -> {
                apiRow.visibility = View.GONE
                appSizeText.visibility = View.GONE
                return
            }
        }

        val normalColor = ContextCompat.getColor(context, BohioR.color.disabled)
        val dangerColor by lazy { ThemeManager.paletteFor(prefs.getTheme(), context).danger }

        if (bindPrefs.apiIndicators) {
            apiRow.visibility = View.VISIBLE
            listOf(minApiText, apiSeparator, targetApiText).forEach(::applyTypeface)

            minApiText.text = minSdk.toString()
            targetApiText.text = targetSdk.toString()

            val isOutdatedTarget = targetSdk < Build.VERSION.SDK_INT
            val apiColor = if (isOutdatedTarget) dangerColor else normalColor

            minApiText.setTextColor(apiColor)
            apiSeparator.setTextColor(apiColor)
            targetApiText.setTextColor(apiColor)
        } else {
            apiRow.visibility = View.GONE
        }

        if (bindPrefs.appSize) {
            appSizeText.visibility = View.VISIBLE
            applyTypeface(appSizeText)

            val sizeBytes = appsProvider.getAppSizeBytes(app)
            appSizeText.text = Formatter.formatShortFileSize(context, sizeBytes)
            appSizeText.setTextColor(
                if (sizeBytes > APP_SIZE_WARNING_BYTES) dangerColor else normalColor
            )
        } else {
            appSizeText.visibility = View.GONE
        }
    }

    private fun showRenameDialog(app: AppsProvider.AppEntry) {
        val currentName = prefs.getCustomName(app) ?: app.label

        val view = LayoutInflater.from(context).inflate(R.layout.dialog_rename_app, null)
        ThemeManager.applyTheme(context, view)
        val input = view.findViewById<EditText>(R.id.edit_text)
        val yesButton = view.findViewById<FrameLayout>(R.id.yes_button)
        val resetButton = view.findViewById<Button>(R.id.reset_button)
        val noButton = view.findViewById<Button>(R.id.no_button)

        input.setText(currentName)
        input.setSelection(input.text.length)

        val dialog = AlertDialog.Builder(context).setView(view).create()

        yesButton.setOnClickListener {
            input.text.toString().trim().let { prefs.setCustomName(app, it) }
            refresh()
            Toast.makeText(
                context,
                context.getString(R.string.toast_label_changed),
                Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
        }

        resetButton.setOnClickListener {
            prefs.clearCustomName(app)
            refresh()
            Toast.makeText(
                context,
                context.getString(R.string.toast_label_changed),
                Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
        }

        noButton.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun showGroupsDialog(app: AppsProvider.AppEntry) {

        val view = View.inflate(context, R.layout.dialog_groups_pick, null)

        val dialog = AlertDialog.Builder(context)
            .setView(view)
            .setCancelable(true)
            .create()

        val closeBtn = view.findViewById<View>(R.id.close_button)
        val container = view.findViewById<RadioGroup>(R.id.groups)

        fun renderGroups() {
            container.removeAllViews()

            val radioGroup = RadioGroup(context)

            val currentGroupId = prefs.getAppGroupId(app)

            // All group IDs (include ungrouped)
            val groupIds = groupsManager.getGroupIds()

            groupIds.forEachIndexed { index, groupId ->
                val isLast = index == groupIds.lastIndex
                val label = prefs.getGroupLabel(groupId)

                val radio = RadioButton(context).apply {
                    id = generateViewId()
                    text = label
                    isChecked = groupId == currentGroupId
                    layoutParams = RadioGroup.LayoutParams(
                        RadioGroup.LayoutParams.MATCH_PARENT,
                        RadioGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = if (isLast) 0 else spToPx(context, 8f)
                    }
                }

                ThemeManager.applyTheme(context, radio)

                radio.setOnClickListener {
                    prefs.setAppGroupId(app, groupId)
                    refresh()
                    dialog.dismiss()
                }

                radioGroup.addView(radio)
            }

            container.addView(radioGroup)
        }

        renderGroups()

        closeBtn.setOnClickListener { dialog.dismiss() }

        ThemeManager.applyTheme(context, view)
        dialog.show()
    }

    private fun setupMultiSelectBar() {
        val root = recyclerView.rootView
        multiSelectBar = root.findViewById(R.id.menu_bar)
        selectedCountText = root.findViewById(R.id.selected_count)
        renameButton = root.findViewById(R.id.rename_btn)
        appSettingsButton = root.findViewById(R.id.app_settings)
        appSettingsIcon = root.findViewById(R.id.app_settings_icon)

        val moveButton = root.findViewById<FrameLayout>(R.id.move_to_group_button)
        val cancelButton = root.findViewById<FrameLayout>(R.id.multi_select_cancel_button)

        moveButton.setOnClickListener { showBatchGroupsDialog() }
        cancelButton.setOnClickListener { exitMultiSelectMode() }

        renameButton?.setOnClickListener {
            getSingleSelectedApp()?.let { app ->
                exitMultiSelectMode()
                showRenameDialog(app)
            }
        }

        appSettingsButton?.setOnClickListener {
            getSingleSelectedApp()?.let { app ->
                exitMultiSelectMode()
                openAppSettings(app)
            }
        }
    }

    private fun getSingleSelectedApp(): AppsProvider.AppEntry? {
        if (selectedApps.size != 1) return null
        val key = selectedApps.first()
        return allAppsCache.find { it.key == key }
    }

    private fun enterMultiSelectMode(app: AppsProvider.AppEntry) {
        isMultiSelectMode = true
        selectedApps.clear()
        selectedApps.add(app.key)
        multiSelectBar?.visibility = View.VISIBLE
        updateMultiSelectBar()
        notifyAdapters()
    }

    private fun exitMultiSelectMode() {
        isMultiSelectMode = false
        selectedApps.clear()
        multiSelectBar?.visibility = View.GONE
        notifyAdapters()
    }

    private fun toggleSelection(app: AppsProvider.AppEntry) {
        val key = app.key
        if (key in selectedApps) {
            selectedApps.remove(key)
            if (selectedApps.isEmpty()) {
                exitMultiSelectMode()
                return
            }
        } else {
            selectedApps.add(key)
        }
        updateMultiSelectBar()
        notifyAdapters()
    }

    private fun updateMultiSelectBar() {
        selectedCountText?.text = context.getString(
            R.string.multi_select_count,
            selectedApps.size
        )
        val selectedApp = getSingleSelectedApp()
        val isSingle = selectedApp != null
        renameButton?.visibility = if (isSingle) View.VISIBLE else View.GONE
        appSettingsButton?.visibility = if (isSingle) View.VISIBLE else View.GONE
        val isPinnedShortcut = selectedApp is AppsProvider.ShortcutEntry && selectedApp.isPinned
        appSettingsIcon?.setImageResource(
            if (isPinnedShortcut) BohioR.drawable.px_trash else BohioR.drawable.px_cog
        )
        appSettingsIcon?.contentDescription = context.getString(
            if (isPinnedShortcut) {
                R.string.btn_remove_shortcut
            } else {
                R.string.ctxmenu_open_settings
            }
        )
    }

    private fun showBatchGroupsDialog() {
        val view = View.inflate(context, R.layout.dialog_groups_pick, null)

        val dialog = AlertDialog.Builder(context)
            .setView(view)
            .setCancelable(true)
            .create()

        val closeBtn = view.findViewById<View>(R.id.close_button)
        val container = view.findViewById<RadioGroup>(R.id.groups)

        fun renderGroups() {
            container.removeAllViews()
            val radioGroup = RadioGroup(context)

            val groupIds = groupsManager.getGroupIds()

            groupIds.forEachIndexed { index, groupId ->
                val isLast = index == groupIds.lastIndex
                val label = prefs.getGroupLabel(groupId)

                val radio = RadioButton(context).apply {
                    id = generateViewId()
                    text = label
                    layoutParams = RadioGroup.LayoutParams(
                        RadioGroup.LayoutParams.MATCH_PARENT,
                        RadioGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = if (isLast) 0 else spToPx(context, 8f)
                    }
                }

                ThemeManager.applyTheme(context, radio)

                radio.setOnClickListener {
                    batchAssignToGroup(groupId)
                    dialog.dismiss()
                }

                radioGroup.addView(radio)
            }

            container.addView(radioGroup)
        }

        renderGroups()
        closeBtn.setOnClickListener { dialog.dismiss() }

        ThemeManager.applyTheme(context, view)
        dialog.show()
    }

    private fun batchAssignToGroup(groupId: String) {
        for (key in selectedApps) {
            val app = allAppsCache.find { it.key == key }
            if (app != null) {
                prefs.setAppGroupId(app, groupId)
            }
        }
        exitMultiSelectMode()
        refresh()
    }

    private fun computeColumnCount(): Int {
        if (!prefs.isMultiColumnEnabled()) return 1
        return context.resources.getInteger(R.integer.app_list_column_count)
    }

    private fun arrangeItemsForColumns(source: List<ListItem>): List<ListItem> {
        val columnCount = computeColumnCount()
        if (columnCount == 1) return source.toList()

        val columns = if (prefs.hasGroupHeaders()) {
            splitItemsByGroupBlocks(source, columnCount)
        } else {
            splitItemsEvenly(source, columnCount)
        }
        val rowCount = columns.maxOfOrNull { it.size } ?: 0

        return buildList(rowCount * columnCount) {
            repeat(rowCount) { row ->
                repeat(columnCount) { column ->
                    add(columns[column].getOrNull(row) ?: ListItem.Empty)
                }
            }
        }
    }

    private fun splitItemsByGroupBlocks(
        source: List<ListItem>,
        columnCount: Int
    ): List<List<ListItem>> {
        val blocks = mutableListOf<List<ListItem>>()
        var currentBlock = mutableListOf<ListItem>()

        source.forEach { item ->
            if (item is ListItem.Header && currentBlock.isNotEmpty()) {
                blocks.add(currentBlock)
                currentBlock = mutableListOf()
            }
            currentBlock.add(item)
        }
        if (currentBlock.isNotEmpty()) blocks.add(currentBlock)

        val columns = List(columnCount) { mutableListOf<ListItem>() }
        if (blocks.isEmpty()) return columns

        val blocksPerColumn = ceil(blocks.size.toFloat() / columnCount).toInt()
        blocks.forEachIndexed { index, block ->
            val column = (index / blocksPerColumn).coerceAtMost(columnCount - 1)
            columns[column].addAll(block)
        }
        return columns
    }

    private fun splitItemsEvenly(
        source: List<ListItem>,
        columnCount: Int
    ): List<List<ListItem>> {
        val itemsPerColumn = ceil(source.size.toFloat() / columnCount).toInt()
        return List(columnCount) { column ->
            val start = (column * itemsPerColumn).coerceAtMost(source.size)
            val end = (start + itemsPerColumn).coerceAtMost(source.size)
            source.subList(start, end)
        }
    }

    private fun configureRecyclerView() {
        layoutManager = GridLayoutManager(context, computeColumnCount())
        recyclerView.layoutManager = layoutManager
        recyclerView.layoutDirection =
            if (bindPrefs.rtlRow) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        recyclerView.adapter = adapter
        recyclerView.itemAnimator = null
        // The default of 5 throws most rows away on collapse, to be inflated again on the next open.
        recyclerView.recycledViewPool.setMaxRecycledViews(VIEW_TYPE_APP, 20)
    }

    private fun notifyAdapters() {
        adapter.notifyDataSetChanged()
    }

    private inner class AppAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var adapterItems: List<ListItem> = emptyList()
        private var submittedPrefs: BindPrefs? = null

        override fun getItemCount(): Int = adapterItems.size

        override fun getItemViewType(position: Int): Int {
            return when (adapterItems[position]) {
                is ListItem.Header -> VIEW_TYPE_GROUP_HEADER
                is ListItem.App -> VIEW_TYPE_APP
                ListItem.Empty -> VIEW_TYPE_EMPTY
            }
        }

        fun updateItems(newItems: List<ListItem>) {
            val oldItems = adapterItems
            val prefsChanged = submittedPrefs != bindPrefs
            submittedPrefs = bindPrefs
            adapterItems = newItems

            if (prefsChanged) {
                notifyDataSetChanged()
                return
            }

            val atTop = !recyclerView.canScrollVertically(-1)
            DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = oldItems.size
                override fun getNewListSize() = newItems.size

                override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                    val old = oldItems[oldPos]
                    val new = newItems[newPos]
                    return when {
                        old is ListItem.Header && new is ListItem.Header -> old.id == new.id
                        old is ListItem.App && new is ListItem.App ->
                            old.info.key == new.info.key

                        else -> old == new
                    }
                }

                override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                    oldItems[oldPos] == newItems[newPos]
            }).dispatchUpdatesTo(this)

            // ponytail: scroll-to-top only when the user was already at the top, so typing
            // keeps the best match visible without yanking a list the user has scrolled.
            if (atTop) layoutManager.scrollToPosition(0)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                VIEW_TYPE_GROUP_HEADER -> GroupHeaderViewHolder(
                    LayoutInflater.from(parent.context)
                        .inflate(R.layout.app_list_header, parent, false)
                )

                VIEW_TYPE_EMPTY -> EmptyViewHolder(Space(parent.context).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })

                else -> AppViewHolder(
                    LayoutInflater.from(parent.context)
                        .inflate(R.layout.list_item_app, parent, false)
                )
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = adapterItems[position]) {
                is ListItem.Header -> bindGroupHeader(holder as GroupHeaderViewHolder, item)
                is ListItem.App -> bindApp(holder as AppViewHolder, item)
                ListItem.Empty -> Unit
            }
        }
    }

    private class GroupHeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val text: TextView = view.findViewById(R.id.header_text)
    }

    private class EmptyViewHolder(view: View) : RecyclerView.ViewHolder(view)

    private class AppViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val label: TextView = view.findViewById(R.id.open_app_button)
        val emptySpace: View = view.findViewById(R.id.empty_space)
        val selectionCheck: ImageView = view.findViewById(R.id.selection_check)
        val icon: ImageView = view.findViewById(R.id.app_icon)
    }

    private fun bindGroupHeader(holder: GroupHeaderViewHolder, item: ListItem.Header) {
        val isRtl = bindPrefs.rtlRow
        holder.itemView.layoutDirection =
            if (isRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        holder.text.layoutDirection =
            if (isRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        holder.text.textAlignment = View.TEXT_ALIGNMENT_VIEW_START

        val fontSize = bindPrefs.groupFontSize
        holder.text.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.toFloat())

        val rowSpacingPx = spToPx(context, bindPrefs.rowSpacing.toFloat())
        holder.text.setPaddingRelative(
            holder.text.paddingStart,
            rowSpacingPx,
            holder.text.paddingEnd,
            rowSpacingPx
        )

        val pinned = item.pinned
        val collapsible = bindPrefs.collapsibleGroups && !pinned
        val isExpanded = item.expanded
        val indicatorSymbol = if (collapsible) {
            context.getString(
                if (isExpanded) {
                    BohioR.string.settings_section_collapse_indicator
                } else {
                    BohioR.string.settings_section_expand_indicator
                }
            )
        } else {
            ""
        }

        val titleText = item.title.uppercase()
        holder.text.text = if (indicatorSymbol.isEmpty()) {
            titleText
        } else if (isRtl) {
            "$titleText $indicatorSymbol"
        } else {
            "$indicatorSymbol $titleText"
        }
        holder.text.setTextColor(bindPrefs.headerColor)
        applyTypeface(holder.text)
        ViewCompat.setAccessibilityHeading(holder.itemView, true)
        holder.itemView.isFocusable = collapsible

        holder.itemView.setOnClickListener(
            if (collapsible) {
                View.OnClickListener {
                    val position = holder.bindingAdapterPosition
                    val offset = holder.itemView.top - recyclerView.paddingTop

                    val currentlyExpanded = prefs.isGroupExpanded(item.id)
                    val shouldExpand = !currentlyExpanded

                    // Toggle the clicked group
                    prefs.setGroupExpanded(item.id, shouldExpand)

                    // If we are expanding and auto‑collapse is on, collapse all other non‑pinned groups
                    if (shouldExpand && prefs.isAutoCollapseGroupsEnabled()) {
                        val toCollapse = getAllGroupIds().filter {
                            it != item.id && !prefs.isGroupKeepExpanded(it) && prefs.isGroupExpanded(
                                it
                            )
                        }.toSet()
                        if (toCollapse.isNotEmpty()) {
                            prefs.setGroupsExpanded(toCollapse, false)
                        }
                    }

                    refresh(reloadApps = false)
                    val newPosition =
                        items.indexOfFirst { it is ListItem.Header && it.id == item.id }
                    if (newPosition != -1) {
                        layoutManager.scrollToPositionWithOffset(newPosition, offset)
                    }
                    if (position != RecyclerView.NO_POSITION) {
                        layoutManager.scrollToPositionWithOffset(position, offset)
                    }
                    if (shouldExpand) onGroupExpanded?.invoke()
                }
            } else {
                null
            }
        )
    }

    private fun bindApp(holder: AppViewHolder, item: ListItem.App) {
        val app = item.info
        val view = holder.itemView
        val showIcons = bindPrefs.showIcons
        renderAppInfo(view, app)
        view.isFocusable = true

        val isRtl = bindPrefs.rtlRow
        view.layoutDirection = if (isRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR

        val fontSize = bindPrefs.appFontSize
        val rowSpacing = bindPrefs.rowSpacing

        holder.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize.toFloat())

        val rowSpacingPx = spToPx(context, rowSpacing.toFloat())
        holder.label.setPaddingRelative(
            holder.label.paddingStart,
            rowSpacingPx,
            holder.label.paddingEnd,
            rowSpacingPx
        )

        // Dynamically scale icon size based on app font size and row spacing
        val iconSizeSp = fontSize.toFloat() * (1f + (rowSpacing - 12f) / 64f)
        val iconSizePx = spToPx(context, iconSizeSp)
        val spacerPx = spToPx(context, iconSizeSp * 0.25f)

        val iconParams = holder.icon.layoutParams
        if (iconParams.width != iconSizePx || iconParams.height != iconSizePx) {
            iconParams.width = iconSizePx
            iconParams.height = iconSizePx
            holder.icon.layoutParams = iconParams
        }
        holder.icon.setPaddingRelative(0, 0, spacerPx, 0)

        val checkSizePx = spToPx(context, iconSizeSp * 0.75f)
        val checkParams = holder.selectionCheck.layoutParams
        if (checkParams.width != checkSizePx || checkParams.height != checkSizePx) {
            checkParams.width = checkSizePx
            checkParams.height = checkSizePx
            holder.selectionCheck.layoutParams = checkParams
        }
        holder.selectionCheck.setPaddingRelative(0, 0, spacerPx, 0)

        val isSelected = app.key in selectedApps
        holder.selectionCheck.visibility = if (isMultiSelectMode) View.VISIBLE else View.GONE
        holder.selectionCheck.alpha = if (isSelected) 1f else 0.3f
        view.isSelected = isSelected

        if (showIcons) {
            holder.icon.setImageDrawable(iconManager.getIcon(app))
            holder.icon.visibility = View.VISIBLE
            holder.icon.setOnClickListener { handleIconClick(app) }
            holder.icon.setOnLongClickListener {
                if (isMultiSelectMode) {
                    toggleSelection(app)
                } else {
                    enterMultiSelectMode(app)
                }
                true
            }
        } else {
            holder.icon.visibility = View.GONE
            holder.icon.setImageDrawable(null)
            holder.icon.setOnClickListener(null)
            holder.icon.setOnLongClickListener(null)
        }

        holder.label.text = item.displayName
        holder.label.setTextColor(bindPrefs.textColor)
        applyTypeface(holder.label)

        val launchOrToggle = View.OnClickListener {
            if (isMultiSelectMode) {
                toggleSelection(app)
            } else {
                launchApp(app)
            }
        }

        view.setOnClickListener(launchOrToggle)
        holder.label.setOnClickListener(launchOrToggle)
        holder.emptySpace.setOnClickListener(launchOrToggle)

        val selectOnLongPress = View.OnLongClickListener {
            if (isMultiSelectMode) {
                toggleSelection(app)
            } else {
                enterMultiSelectMode(app)
            }
            true
        }
        view.setOnLongClickListener(selectOnLongPress)
        holder.label.setOnLongClickListener(selectOnLongPress)
        holder.emptySpace.setOnLongClickListener {
            if (isMultiSelectMode) {
                toggleSelection(app)
            } else {
                context.startActivity(Intent(context, SettingsActivity::class.java))
            }
            true
        }
    }

    private data class BindPrefs(
        val iconSource: String,
        val iconPack: String,
        val rtlRow: Boolean,
        val appFontSize: Int,
        val groupFontSize: Int,
        val rowSpacing: Int,
        val collapsibleGroups: Boolean,
        val theme: String,
        val textColor: Int,
        val headerColor: Int,
        val typeface: Typeface?,
        val apiIndicators: Boolean,
        val appSize: Boolean,
    ) {
        val showIcons: Boolean get() = iconSource != PrefsManager.IconSource.NONE
    }

    private sealed class ListItem {
        data class Header(
            val id: String,
            val title: String,
            val expanded: Boolean,
            val pinned: Boolean
        ) : ListItem()

        data class App(
            val info: AppsProvider.AppEntry,
            val displayName: String
        ) : ListItem()

        data object Empty : ListItem()
    }

}