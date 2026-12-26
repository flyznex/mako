package com.rama.mako.activities

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Space
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import com.rama.bohio.R as BohioR
import com.rama.mako.CsActivity
import com.rama.mako.R
import com.rama.mako.managers.AppListManager
import com.rama.mako.managers.AppsProvider
import com.rama.mako.managers.BatteryManager
import com.rama.mako.managers.ClockManager
import com.rama.mako.managers.HomeBackgroundManager
import com.rama.mako.managers.PrefsManager
import com.rama.mako.managers.PrefsManager.FileKeys
import com.rama.bohio.managers.ThemeManager
import kotlin.math.abs

class MainActivity : CsActivity() {

    private lateinit var timeText: TextView
    private lateinit var dateText: TextView
    private lateinit var batteryText: TextView
    private lateinit var appList: RecyclerView
    private lateinit var homeHeader: View

    private lateinit var clockManager: ClockManager
    private lateinit var batteryManager: BatteryManager
    private lateinit var appListManager: AppListManager
    private lateinit var appsProvider: AppsProvider

    private lateinit var homeBackgroundManager: HomeBackgroundManager
    private lateinit var rootView: View

    private lateinit var searchField: EditText
    private lateinit var searchIcon: FrameLayout
    private lateinit var clearBtn: FrameLayout
    private var isSearchBarAlwaysVisible = false

    private var isSearchExpanded = false
    private var keepListOnKeyboardHide = false
    private var isProgrammaticSearchUpdate = false
    private val searchDebounceHandler = Handler(Looper.getMainLooper())
    private var searchDebounceRunnable: Runnable? = null
    private var autoLaunchRunnable: Runnable? = null
    private var autoLaunchGeneration = 0
    private var swipeUpCanStart = false
    private var resumeRefreshRunnable: Runnable? = null
    private var currentSearchQuery: String = ""
    private var wallpaperReceiverRegistered = false
    private var lastAppliedBackgroundMode: String? = null
    private var lastAppliedWallpaperSignature: Int? = null
    private var lastAppliedTheme: String? = null
    private lateinit var lockButton: FrameLayout
    private lateinit var lockButtonIcon: ImageView
    private var lastAppliedLanguage: String? = null

    companion object {
        private const val WALLPAPER_CHANGED_ACTION = "android.intent.action.WALLPAPER_CHANGED"
        private const val AUTO_LAUNCH_DELAY_MS = 250L
        private const val SWIPE_UP_MIN_DISTANCE_DP = 80
        private const val SWIPE_UP_MIN_VELOCITY_DP = 600
    }

    private val wallpaperChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == WALLPAPER_CHANGED_ACTION) {
                startActivity(
                    Intent(this@MainActivity, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                )
            }
        }
    }

    private var privacySpaceReceiverRegistered = false

    private val privacySpaceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_PROFILE_AVAILABLE,
                Intent.ACTION_PROFILE_UNAVAILABLE -> {
                    appListManager.refresh()
                    updateLockButton()
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_F10 -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }

            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun updateLockButton() {
        if (appsProvider.hasPrivateSpace()) {
            lockButton.visibility = View.VISIBLE

            val isLocked = appsProvider.isPrivateSpaceLocked() ?: return

            lockButtonIcon.setImageResource(
                if (isLocked) BohioR.drawable.px_lock
                else BohioR.drawable.px_lock_open
            )

        } else {
            lockButton.visibility = View.GONE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PrefsManager.getInstance(this).initPrefs()
        setContentView(R.layout.view_home)

        rootView = findViewById(R.id.root)
        applyEdgeToEdgePadding(rootView)
        applyCurrentTheme(rootView)
        rootView.isFocusableInTouchMode = false
        rootView.requestFocus()
        val palette = ThemeManager.paletteFor(prefs.getTheme())

        homeBackgroundManager = HomeBackgroundManager(this)
        applyHomeBackground(force = true)

        appList = findViewById(R.id.app_list)
        homeHeader = findViewById(R.id.apps_layout)

        timeText = homeHeader.findViewById(R.id.time)
        dateText = homeHeader.findViewById(R.id.date)
        batteryText = homeHeader.findViewById(R.id.battery)

        clockManager = ClockManager(timeText, dateText, this)
        timeText.setOnClickListener { openSystemClock() }
        dateText.setOnClickListener { openDateApp() }

        batteryManager = BatteryManager(
            context = this,
            callback = { status -> batteryText.text = status },
        )

        appsProvider = AppsProvider(this)
        appListManager = AppListManager(
            this,
            appList,
            appsProvider
        ) {
            if (isSearchExpanded) {
                resetSearch()
            }
        }
        appListManager.onGroupExpanded = {
            if (prefs.isSearchVisible() && !appListManager.isInMultiSelectMode()) {
                focusSearch()
                keepListOnKeyboardHide = true
            }
        }
        appListManager.setup()

        lockButton = homeHeader.findViewById(R.id.lock_btn)
        lockButtonIcon = lockButton.findViewById(R.id.lock_icon)

        updateLockButton()

        lockButton.setOnClickListener {
            val isLocked = appsProvider.isPrivateSpaceLocked() ?: return@setOnClickListener

            if (appsProvider.setPrivateSpaceLocked(!isLocked)) {
                updateLockButton()
            }
        }

        timeText.setTextColor(palette.h1)

        val openSettingsOnLongPress = View.OnLongClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
            true
        }
        homeHeader.setOnLongClickListener(openSettingsOnLongPress)

        val emptySpaceLongPressDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(event: MotionEvent): Boolean = true

                override fun onLongPress(event: MotionEvent) {
                    val child = appList.findChildViewUnder(event.x, event.y)
                    if (child == null || child is Space) {
                        appList.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                    }
                }
            }
        )
        appList.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(view: RecyclerView, event: MotionEvent): Boolean {
                emptySpaceLongPressDetector.onTouchEvent(event)
                return false
            }
        })

        initSearchbar()
        appList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) cancelAutoLaunch()
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (appListManager.handleBackPress()) return

                closeSearchAndList()
            }
        })

        // While the keyboard is open, back goes to the keyboard and never reaches the callback above.
        var imeWasVisible = false
        ViewCompat.setOnApplyWindowInsetsListener(appList) { _, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val dismissed = imeWasVisible && !imeVisible
            imeWasVisible = imeVisible
            if (dismissed && hasWindowFocus() && searchField.hasFocus() &&
                searchField.text.isEmpty() && !appListManager.isInMultiSelectMode()
            ) {
                if (keepListOnKeyboardHide) keepListOnKeyboardHide = false
                else appList.post { closeSearchAndList() }
            }
            insets
        }

    }

    private fun closeSearchAndList() {
        if (isSearchBarAlwaysVisible) resetSearch() else if (isSearchExpanded) collapseSearch()
        if (prefs.getBoolean(FileKeys.GROUPS_COLLAPSIBLE, true)) appListManager.collapseAllGroups()
    }

    private fun initSearchbar() {
        searchField = findViewById(R.id.search_field)
        searchIcon = homeHeader.findViewById(R.id.search_icon)
        clearBtn = findViewById(R.id.clear_field)

        searchField.visibility = View.GONE
        clearBtn.visibility = View.GONE

        searchIcon.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)

            if (searchField.hasFocus()) collapseSearch() else focusSearch()
        }

        searchField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isProgrammaticSearchUpdate) return

                val query = s.toString()

                cancelAutoLaunch()
                searchDebounceRunnable?.let { searchDebounceHandler.removeCallbacks(it) }

                searchDebounceRunnable = Runnable {
                    currentSearchQuery = query
                    val generation = autoLaunchGeneration
                    appListManager.filter(currentSearchQuery) {
                        if (generation == autoLaunchGeneration) scheduleAutoLaunch()
                    }
                }
                searchDebounceHandler.postDelayed(searchDebounceRunnable!!, 300)

                clearBtn.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
            }

            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        searchField.setOnEditorActionListener { _, actionId, event ->
            val isEnterKey =
                event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId != EditorInfo.IME_ACTION_SEARCH && !isEnterKey) {
                return@setOnEditorActionListener false
            }
            launchFirstSearchResult()
            true
        }

        clearBtn.setOnClickListener {
            cancelAutoLaunch()
            clearSearchQuery()
            clearBtn.visibility = View.GONE
        }
    }

    private fun expandSearch() {
        isSearchExpanded = true

        searchField.visibility = View.VISIBLE
        if (!isSearchBarAlwaysVisible)
            searchField.requestFocus()

        val scaleX = ObjectAnimator.ofFloat(searchField, "scaleX", 0.8f, 1f)
        val scaleY = ObjectAnimator.ofFloat(searchField, "scaleY", 0.8f, 1f)
        val alpha = ObjectAnimator.ofFloat(searchField, "alpha", 0f, 1f)

        AnimatorSet().apply {
            playTogether(scaleX, scaleY, alpha)
            duration = 300
            interpolator = OvershootInterpolator(1.5f)
            start()
        }

        val imm =
            getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(searchField, 0)
    }

    private fun collapseSearch(clearQuery: Boolean = true, hideKeyboard: Boolean = true) {
        cancelAutoLaunch()
        keepListOnKeyboardHide = false
        isSearchExpanded = false

        searchField.visibility = View.GONE
        clearBtn.visibility = View.GONE
        searchField.clearFocus()

        if (clearQuery) clearSearchQuery()
        if (hideKeyboard) hideKeyboard()
    }

    // Leaves the list open with an empty search field, so coming home does not need a new swipe.
    private fun resetSearch() {
        cancelAutoLaunch()
        keepListOnKeyboardHide = false
        clearBtn.visibility = View.GONE
        searchField.clearFocus()
        clearSearchQuery()
        hideKeyboard()
    }

    private fun clearSearchQuery() {
        currentSearchQuery = ""
        searchDebounceRunnable?.let { searchDebounceHandler.removeCallbacks(it) }
        isProgrammaticSearchUpdate = true
        searchField.text.clear()
        isProgrammaticSearchUpdate = false
        appListManager.filter("")
    }

    private fun hideKeyboard() {
        val imm =
            getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(searchField.windowToken, 0)
    }

    private fun cancelAutoLaunch() {
        autoLaunchGeneration++
        autoLaunchRunnable?.let { searchDebounceHandler.removeCallbacks(it) }
        autoLaunchRunnable = null
    }

    private fun scheduleAutoLaunch() {
        cancelAutoLaunch()
        if (!prefs.isAutoLaunchSingleResultEnabled()) return
        val app = appListManager.autoLaunchCandidate ?: return
        val runnable = Runnable {
            autoLaunchRunnable = null
            appListManager.launchApp(app)
        }
        autoLaunchRunnable = runnable
        searchDebounceHandler.postDelayed(runnable, AUTO_LAUNCH_DELAY_MS)
    }

    private fun launchFirstSearchResult() {
        cancelAutoLaunch()
        searchDebounceRunnable?.let { searchDebounceHandler.removeCallbacks(it) }
        if (appListManager.isInMultiSelectMode()) return
        currentSearchQuery = searchField.text.toString()
        appListManager.filter(currentSearchQuery, sync = true)
        appListManager.firstSearchResult()?.let { appListManager.launchApp(it) }
    }

    private val swipeUpDetector by lazy {
        val density = resources.displayMetrics.density
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null || !swipeUpCanStart) return false
                if (!prefs.isSearchVisible() || appListManager.isInMultiSelectMode()) return false

                val dy = e1.y - e2.y
                val dx = abs(e2.x - e1.x)
                val isSwipeUp = dy > SWIPE_UP_MIN_DISTANCE_DP * density &&
                        dy > dx * 2 &&
                        -velocityY > SWIPE_UP_MIN_VELOCITY_DP * density
                if (isSwipeUp) {
                    keepListOnKeyboardHide = false
                    appListManager.expandAllGroups()
                    focusSearch()
                }
                return isSwipeUp
            }
        })
    }

    private fun focusSearch() {
        if (searchField.hasFocus()) return
        if (!isSearchExpanded) {
            expandSearch()
            return
        }
        searchField.requestFocus()
        val imm =
            getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(searchField, 0)
    }

    override fun onResume() {
        super.onResume()
        registerWallpaperReceiverIfNeeded()
        registerPrivacySpaceReceiverIfNeeded()
        clockManager.start()
        batteryManager.register()

        val currentLanguage = prefs.getAppLanguage()
        if (lastAppliedLanguage != null && lastAppliedLanguage != currentLanguage) {
            recreate()
            return
        }

        applyHomeBackground(force = true)
        val wasSearchBarAlwaysVisible = isSearchBarAlwaysVisible
        syncSettings()

        if (prefs.shouldCollapseGroupsOnHomeFocus()) appListManager.collapseAllGroups()

        schedulePostResumeRefresh()

        if (isSearchBarAlwaysVisible) {
            expandSearch()
            resetSearch()
        } else if (isSearchExpanded) {
            if (prefs.isSearchVisible() &&
                !prefs.shouldCollapseGroupsOnHomeFocus() &&
                !wasSearchBarAlwaysVisible
            ) {
                resetSearch()
            } else {
                collapseSearch()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        clockManager.stop()
        batteryManager.unregister()
        cancelAutoLaunch()
        searchDebounceRunnable?.let { searchDebounceHandler.removeCallbacks(it) }
        unregisterWallpaperReceiverIfNeeded()
        unregisterPrivacySpaceReceiverIfNeeded()
        clearPendingResumeRefresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterWallpaperReceiverIfNeeded()
        unregisterPrivacySpaceReceiverIfNeeded()
        clearPendingResumeRefresh()

        searchDebounceRunnable?.let { searchDebounceHandler.removeCallbacks(it) }

        if (::appListManager.isInitialized) {
            appListManager.destroy()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            swipeUpCanStart = !appList.canScrollVertically(1) &&
                    appList.scrollState == RecyclerView.SCROLL_STATE_IDLE
        }
        swipeUpDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun syncSettings() {
        val searchVisible = prefs.isSearchVisible()

        isSearchBarAlwaysVisible = prefs.isSearchBarAlwaysVisible()
        timeText.visibility =
            if (prefs.getClockFormat() != PrefsManager.ClockFormat.NONE) View.VISIBLE else View.GONE
        homeHeader.findViewById<View>(R.id.date_row).visibility =
            if (prefs.isDateVisible()) View.VISIBLE else View.GONE
        homeHeader.findViewById<View>(R.id.battery_row).visibility =
            if (prefs.isBatteryVisible()) View.VISIBLE else View.GONE
        findViewById<View>(R.id.searchbar).visibility =
            if (searchVisible) View.VISIBLE else View.GONE
        searchIcon.visibility =
            if (searchVisible && !isSearchBarAlwaysVisible) View.VISIBLE else View.GONE
    }

    private fun resolveConfiguredApp(storedValue: String): AppsProvider.AppEntry? {
        if (storedValue.isEmpty()) return null
        val allApps = appsProvider.getAll()
        return allApps.firstOrNull { PrefsManager.FileKeys.appKey(it) == storedValue }
            ?: allApps.filterIsInstance<AppsProvider.ActivityEntry>()
                .firstOrNull { it.packageName == storedValue }
    }

    // --- Open date app ---
    private fun openDateApp() {
        val packageName = prefs.getDateApp()
        if (packageName.isNotEmpty()) {
            val app = resolveConfiguredApp(packageName)
            if (app != null) {
                if (!appsProvider.launch(app)) {
                    Toast.makeText(
                        this,
                        getString(R.string.toast_unable_launch_app),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return
            }
        }
    }

    // --- Open system clock safely ---
    private fun openSystemClock() {
        val packageName = prefs.getClockApp()
        if (packageName.isNotEmpty()) {
            val app = resolveConfiguredApp(packageName)
            if (app != null) {
                if (!appsProvider.launch(app)) {
                    Toast.makeText(
                        this,
                        getString(R.string.toast_unable_launch_app),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return
            }
        }
        val intent = Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }

    // The only place in the app where FLAG_SHOW_WALLPAPER is ever set.
    // All other activities get bg_1 via CsActivity.applyWindowBackground().
    private fun applyHomeBackground(force: Boolean = false) {
        val mode = prefs.getHomeBackgroundMode()
        val wallpaperSignature = homeBackgroundManager.getWallpaperSignature()
        val theme = prefs.getTheme()

        if (!force &&
            mode == lastAppliedBackgroundMode &&
            wallpaperSignature == lastAppliedWallpaperSignature &&
            theme == lastAppliedTheme
        ) return

        if (mode == PrefsManager.BackgroundMode.WALLPAPER) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            window.navigationBarColor = Color.TRANSPARENT
            rootView.background = homeBackgroundManager.createWallpaperOverlayDrawable()
        } else {
            applyWindowBackground()
            homeBackgroundManager.applyTo(rootView, mode)
        }

        rootView.invalidate()
        rootView.requestLayout()

        lastAppliedBackgroundMode = mode
        lastAppliedWallpaperSignature = wallpaperSignature
        lastAppliedTheme = theme
    }

    private fun schedulePostResumeRefresh() {
        clearPendingResumeRefresh()

        resumeRefreshRunnable = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            appListManager.refresh(reloadApps = false)
            appListManager.refreshAppsAsync()
            batteryManager.forceUpdate()
        }

        rootView.post(resumeRefreshRunnable)
    }

    private fun clearPendingResumeRefresh() {
        resumeRefreshRunnable?.let {
            rootView.removeCallbacks(it)
        }
        resumeRefreshRunnable = null
    }

    private fun registerWallpaperReceiverIfNeeded() {
        if (wallpaperReceiverRegistered) return

        val filter = IntentFilter(WALLPAPER_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                wallpaperChangedReceiver,
                filter,
                RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(wallpaperChangedReceiver, filter)
        }

        wallpaperReceiverRegistered = true
    }

    private fun unregisterWallpaperReceiverIfNeeded() {
        if (!wallpaperReceiverRegistered) return

        runCatching { unregisterReceiver(wallpaperChangedReceiver) }
        wallpaperReceiverRegistered = false
    }

    private fun registerPrivacySpaceReceiverIfNeeded() {
        if (privacySpaceReceiverRegistered) return

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PROFILE_AVAILABLE)
            addAction(Intent.ACTION_PROFILE_UNAVAILABLE)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                privacySpaceReceiver,
                filter,
                RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(privacySpaceReceiver, filter)
        }

        privacySpaceReceiverRegistered = true
    }

    private fun unregisterPrivacySpaceReceiverIfNeeded() {
        if (!privacySpaceReceiverRegistered) return

        runCatching { unregisterReceiver(privacySpaceReceiver) }
        privacySpaceReceiverRegistered = false
    }
}
