package com.github.gotify.personal

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.SharedPreferences
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.gotify.CoilInstance
import com.github.gotify.R
import com.github.gotify.Settings
import com.github.gotify.databinding.ActivityMessagesBinding
import com.github.gotify.databinding.PersonalLoginBinding
import com.github.gotify.databinding.PersonalMessageDetailBinding
import com.github.gotify.messages.ListMessageAdapter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.zgotify.app.Api
import com.zgotify.app.ApiException
import com.zgotify.app.ApiInboxRemote
import com.zgotify.app.BackgroundNotifications
import com.zgotify.app.GuardedInboxRemote
import com.zgotify.app.InboxRow
import com.zgotify.app.InboxSync
import com.zgotify.app.Profile
import com.zgotify.app.ProfileStore
import com.zgotify.app.RoomMessageCache
import com.zgotify.app.StaleSessionException
import com.zgotify.app.StateField
import com.zgotify.app.TeamWorkflow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** Personal transport, upstream drawer and message renderer. */
internal class PersonalMessagesActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMessagesBinding
    private lateinit var profiles: ProfileStore
    private lateinit var cache: RoomMessageCache
    private lateinit var sync: InboxSync
    private lateinit var adapter: ListMessageAdapter
    private var rows = listOf<InboxRow>()
    private var topics = listOf<Pair<Long, String>>()
    private var filter = ALL
    private var workflowFilter: String? = null
    private var onlyUnread = false
    private var onlyHidden = false
    private var topicId: Long? = null
    private var nextBefore: Long? = null
    private var loading = false
    private val selected = mutableSetOf<Long>()
    private lateinit var selectionToolbar: com.google.android.material.appbar.MaterialToolbar
    private var browsingHistory = false
    private var workflowSyncRunning = false
    private var updateOpenDetail: (() -> Unit)? = null
    @Volatile private var epoch = 0L
    @Volatile private var loginDialog: androidx.appcompat.app.AlertDialog? = null
    private var offerReceptionAfterLogin = false
    private var pendingLink: android.net.Uri? = null
    private var openingNotification = false
    private var detailDialog: android.app.Dialog? = null
    private val main = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            receptionStatus()
            if (!loading) {
                if (browsingHistory || selected.isNotEmpty() || updateOpenDetail != null) syncWorkflows()
                else refresh(quiet = true)
            }
            main.postDelayed(this, 15000)
        }
    }
    private val newMessages = Runnable { if (!loading && !browsingHistory && selected.isEmpty()) refresh() }
    private val receptionListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        main.post { receptionStatus() }
        val profile = profiles.active()
        if (profile != null && profile.personId > 0 && key == "cursor_${BackgroundNotifications.identity(profile)}") {
            main.removeCallbacks(newMessages)
            main.postDelayed(newMessages, 250)
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) BackgroundNotifications.setEnabled(this, true)
        else showNotice(getString(R.string.permissions_notification_denied_temp))
        invalidateOptionsMenu(); receptionStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profiles = ProfileStore(this)
        cache = RoomMessageCache(applicationContext)
        sync = InboxSync(cache)
        binding = ActivityMessagesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.appBarDrawer.toolbar.apply {
            minimumHeight = layoutParams.height
            layoutParams = layoutParams.apply { height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT }
        }
        setSupportActionBar(binding.appBarDrawer.toolbar)
        setupSelectionToolbar()
        title = getString(R.string.personal_inbox)
        val toggle = ActionBarDrawerToggle(this, binding.drawerLayout, binding.appBarDrawer.toolbar,
            R.string.personal_drawer_open, R.string.personal_drawer_close)
        binding.drawerLayout.addDrawerListener(toggle)
        toggle.syncState()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                } else if (selected.isNotEmpty()) clearSelection() else finish()
            }
        })
        binding.messagesView.layoutManager = LinearLayoutManager(this)
        binding.messagesView.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))
        binding.messagesView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && !view.canScrollVertically(1) && nextBefore != null) refresh(append = true)
            }
        })
        binding.swipeRefresh.setOnRefreshListener { refresh() }
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ -> binding.messagesView.canScrollVertically(-1) }
        binding.learnGotify.visibility = View.GONE
        binding.navView.getHeaderView(0).findViewById<ImageButton>(R.id.refresh_all).apply {
            setImageResource(R.drawable.ic_account_chevron)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
        }
        pendingLink = savedInstanceState?.getString("personal_link")?.let(android.net.Uri::parse) ?: intent.data
        filter = if (savedInstanceState?.getInt("personal_filter") == FAVORITES) FAVORITES else ALL
        workflowFilter = savedInstanceState?.getString("personal_workflow_filter")
        onlyUnread = savedInstanceState?.getBoolean("personal_only_unread") ?: false
        onlyHidden = savedInstanceState?.getBoolean("personal_only_hidden") ?: false
        topicId = savedInstanceState?.getLong("personal_topic", 0)?.takeIf { it > 0 }
        val header = binding.navView.getHeaderView(0)
        header.setOnClickListener {
            binding.drawerLayout.closeDrawers()
            chooseAccount()
        }
        setupFilters()
        acceptLink()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingLink = intent.data
        if (pendingLink != null) {
            detailDialog?.dismiss()
            if (selected.isNotEmpty()) clearSelection()
            topics = emptyList()
        }
        openingNotification = false
        epoch++
        loading = false
        workflowSyncRunning = false
        rows = emptyList()
        nextBefore = null
        acceptLink()
        refresh()
    }

    private fun acceptLink() {
        val link = pendingLink ?: return
        if (link.scheme != "zgotify" || link.host != "inbox") { pendingLink = null; return }
        val profile = profiles.all().find { it.personId > 0 && it.cacheKey == link.getQueryParameter("account") }
        if (profile == null) pendingLink = null else profiles.select(profile)
        intent.data = null
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putString("personal_link", pendingLink?.toString())
        out.putInt("personal_filter", filter)
        out.putString("personal_workflow_filter", workflowFilter)
        out.putBoolean("personal_only_unread", onlyUnread)
        out.putBoolean("personal_only_hidden", onlyHidden)
        topicId?.let { out.putLong("personal_topic", it) }
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        epoch++
        openingNotification = false
        loading = false
        rows = emptyList()
        nextBefore = null
        adapter = ListMessageAdapter(this, Settings(this), CoilInstance.get(this), personalActions = true,
            openPersonal = ::openMessage, selectPersonal = ::selectMessage,
            personalMenu = { id, anchor ->
                if (selected.isEmpty()) rows.find { it.message.id == id }?.let { actions(it, anchor) }
            }) {}
        binding.messagesView.adapter = adapter
        render()
        drawer()
        val profile = profiles.active()
        if (profile == null || profile.token.isEmpty()) login(profile) else refresh()
        if (offerReceptionAfterLogin) {
            offerReceptionAfterLogin = false
            offerReception()
        }
        getSharedPreferences("background_notifications", MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(receptionListener)
        main.postDelayed(poll, 15000)
        BackgroundNotifications.ensure(this, refreshNow = true)
        receptionStatus()
    }

    override fun onPause() {
        if (selected.isNotEmpty()) clearSelection()
        epoch++
        main.removeCallbacks(poll)
        main.removeCallbacks(newMessages)
        getSharedPreferences("background_notifications", MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(receptionListener)
        super.onPause()
    }

    override fun onDestroy() {
        epoch++
        val dialog = loginDialog
        loginDialog = null
        dialog?.dismiss()
        detailDialog?.dismiss()
        worker.execute { cache.close() }
        super.onDestroy()
    }

    private fun drawer() {
        val header = binding.navView.getHeaderView(0)
        val profile = profiles.active()
        header.contentDescription = listOfNotNull(profile?.username, getString(R.string.personal_accounts)).joinToString(" · ")
        header.findViewById<TextView>(R.id.header_user).apply {
            text = profile?.username ?: getString(R.string.personal_login)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        header.findViewById<TextView>(R.id.header_connection).text = profile?.server.orEmpty()
        header.findViewById<TextView>(R.id.header_version).visibility = View.GONE
        binding.navView.menu.apply {
            clear()
            add(1, ALL, 0, R.string.personal_messages).setIcon(R.drawable.ic_dashboard)
            add(1, FAVORITES, 1, R.string.personal_favorites).setIcon(android.R.drawable.btn_star)
            add(2, SETTINGS, 2, R.string.personal_settings).setIcon(R.drawable.ic_settings)
            setGroupCheckable(1, true, true)
            findItem(filter).isChecked = true
        }
        binding.navView.setNavigationItemSelectedListener { item ->
            binding.drawerLayout.closeDrawers()
            when (item.itemId) {
                ALL, FAVORITES -> {
                    if (filter != item.itemId) {
                        filter = item.itemId
                        clearFilters()
                        binding.workflowTabs.selectTab(binding.workflowTabs.getTabAt(0))
                    }
                    render()
                }
                SETTINGS -> settings()
            }
            true
        }
    }

    private fun clearFilters() {
        clearSourceFilter()
        workflowFilter = null
        onlyUnread = false
        onlyHidden = false
    }

    private fun clearSourceFilter() {
        topicId = null
    }

    private fun setupFilters() {
        binding.workflowTabs.apply {
            addTab(newTab().setText(R.string.personal_all_statuses))
            workflowStatuses.forEach { addTab(newTab().setText(workflowLabel(it))) }
            selectTab(getTabAt(workflowStatuses.indexOf(workflowFilter) + 1))
            addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                    workflowFilter = workflowStatuses.getOrNull(tab.position - 1)
                    render()
                }

                override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) = Unit
                override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) = Unit
            })
        }
        binding.openFilters.setOnClickListener { showFilters() }
    }

    private fun showFilters() {
        if (profiles.active() == null) return
        val form = com.github.gotify.databinding.PersonalInboxFiltersBinding.inflate(layoutInflater)
        val options = topics.toList()
        val labels = listOf(getString(R.string.personal_all_sources)) + options.map { it.second }
        form.filterTopic.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
            .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        form.filterTopic.setSelection(options.indexOfFirst { it.first == topicId } + 1)
        form.filterUnread.isChecked = onlyUnread
        form.filterHidden.isChecked = onlyHidden
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.personal_filters)
            .setView(form.root)
            .setNegativeButton(R.string.personal_cancel, null)
            .setNeutralButton(R.string.personal_reset_filters) { _, _ ->
                clearSourceFilter(); onlyUnread = false; onlyHidden = false
                render()
            }
            .setPositiveButton(R.string.personal_apply_filters) { _, _ ->
                topicId = options.getOrNull(form.filterTopic.selectedItemPosition - 1)?.first
                    ?.takeIf { id -> topics.any { it.first == id } }
                onlyUnread = form.filterUnread.isChecked
                onlyHidden = form.filterHidden.isChecked
                render()
            }.show()
    }

    private fun render() {
        title = getString(if (filter == FAVORITES) R.string.personal_favorites else R.string.personal_inbox)
        val tab = binding.workflowTabs.getTabAt(workflowStatuses.indexOf(workflowFilter) + 1)
        if (tab != null && !tab.isSelected) {
            binding.workflowTabs.selectTab(tab)
            return
        }
        binding.personalFilters.visibility = if (profiles.active() != null && selected.isEmpty()) View.VISIBLE else View.GONE
        val summary = listOfNotNull(
            topics.find { it.first == topicId }?.second,
            getString(R.string.personal_only_unread).takeIf { onlyUnread },
            getString(R.string.personal_hidden).takeIf { onlyHidden }
        )
        binding.filterSummary.text = summary.joinToString(" · ")
        binding.filterSummary.visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
        val visible = rows.filter { row ->
            val state = row.message.state
            (topicId == null || row.message.topicId == topicId) &&
                (workflowFilter == null || row.message.workflow?.status == workflowFilter) &&
                (!onlyUnread || !state.read) && state.hidden == onlyHidden &&
                (filter != FAVORITES || state.favorite)
        }
        val sources = topics.toMap()
        adapter.submitList(visible.map {
            it.presentation().copy(selected = it.message.id in selected, selecting = selected.isNotEmpty(),
                sourceName = sources[it.message.topicId])
        })
        binding.flipper.displayedChild = if (visible.isEmpty()) 1 else 0
        binding.noMessages.findViewById<TextView>(R.id.textView2).setText(
            if (nextBefore != null && visible.isEmpty()) R.string.personal_empty_page else R.string.no_messages_yet,
        )
        invalidateOptionsMenu()
        receptionStatus()
    }

    private fun receptionStatus() {
        val profile = profiles.active()
        supportActionBar?.subtitle = profile?.let {
            "${it.username} · ${if (BackgroundNotifications.connected(this, it)) "已连接" else "离线"}"
        }
    }

    private fun offerReception() {
        val prefs = getSharedPreferences("personal_ui", MODE_PRIVATE)
        if (prefs.getBoolean("reception_offered", false)) return
        prefs.edit().putBoolean("reception_offered", true).apply()
        if (BackgroundNotifications.enabled(this)) return
        MaterialAlertDialogBuilder(this).setTitle("开启后台接收？")
            .setMessage("接收此设备上已登录账号的新消息通知。")
            .setPositiveButton("开启") { _, _ -> enableReception() }
            .setNegativeButton("稍后", null).show()
    }

    private fun enableReception() {
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else BackgroundNotifications.setEnabled(this, true)
        invalidateOptionsMenu(); receptionStatus()
    }

    private fun openMessage(id: Long) {
        if (selected.isNotEmpty()) { selectMessage(id); return }
        val row = rows.find { it.message.id == id } ?: return
        detailDialog?.dismiss()
        val dialog = android.app.Dialog(this, R.style.AppTheme_NoActionBar)
        detailDialog = dialog
        val detail = PersonalMessageDetailBinding.inflate(dialog.layoutInflater)
        ViewCompat.setOnApplyWindowInsetsListener(detail.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        detail.detailTitle.text = row.message.title
        val sentAt = formatDetailTime(java.time.OffsetDateTime.parse(row.message.createdAt))
        val source = topics.find { it.first == row.message.topicId }?.second
            ?: getString(R.string.personal_message_unknown_source)
        detail.detailFooter.text = getString(R.string.personal_message_detail_footer, source, sentAt)
        detail.detailBody.apply {
            if (row.message.contentType == "text/markdown") {
                com.github.gotify.MarkwonFactory.createForMessage(this@PersonalMessagesActivity,
                    CoilInstance.get(this@PersonalMessagesActivity)).setMarkdown(this, row.message.body)
            } else {
                autoLinkMask = android.text.util.Linkify.WEB_URLS
                text = row.message.body
                movementMethod = android.text.method.LinkMovementMethod.getInstance()
            }
        }
        val workflowView = detail.detailWorkflow
        val detailMenu = detail.detailToolbar.menu
        val changeState = detailMenu.add(Menu.NONE, 1, Menu.NONE, R.string.personal_workflow_change)
        changeState.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        val personalItems = personalActionLabels(row).map { label -> detailMenu.add(label) }
        val updateWorkflow = {
            val current = rows.find { it.message.id == id }
            val workflow = current?.message?.workflow
            changeState.isVisible = workflow != null
            current?.let { personalActionLabels(it).zip(personalItems).forEach { (label, item) -> item.setTitle(label) } }
            workflowView.visibility = if (workflow == null) View.GONE else View.VISIBLE
            val handled = workflow?.takeIf { it.status != "pending" }
            val time = handled?.updatedAt?.let {
                formatDetailTime(java.time.OffsetDateTime.parse(it))
            }
            workflowView.text = workflow?.let {
                val label = workflowLabel(it.status)
                if (handled == null) label else getString(R.string.personal_message_workflow_status, label)
            }.orEmpty()
            val actor = handled?.actorName
            detail.detailWorkflowActor.visibility = if (actor == null) View.GONE else View.VISIBLE
            detail.detailWorkflowActor.text = actor?.let { getString(R.string.personal_message_workflow_actor, it) }
            detail.detailWorkflowTime.visibility = if (time == null) View.GONE else View.VISIBLE
            detail.detailWorkflowTime.text = time?.let { getString(R.string.personal_message_workflow_time, it) }
        }
        detail.detailToolbar.apply {
            setTitle(R.string.personal_message_detail)
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationContentDescription(R.string.personal_close)
            setNavigationOnClickListener { dialog.dismiss() }
            setOnMenuItemClickListener {
                val current = rows.find { it.message.id == id } ?: return@setOnMenuItemClickListener false
                when {
                    it === changeState -> chooseWorkflow(current)
                    else -> performPersonalAction(current, personalItems.indexOf(it))
                }
                true
            }
        }
        dialog.setContentView(detail.root)
        updateOpenDetail = updateWorkflow
        updateWorkflow()
        dialog.setOnDismissListener {
            if (detailDialog === dialog) {
                detailDialog = null
                updateOpenDetail = null
            }
        }
        dialog.show()
        dialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val surface = com.google.android.material.color.MaterialColors.getColor(
                detail.root, com.google.android.material.R.attr.colorSurface)
            val light = androidx.core.graphics.ColorUtils.calculateLuminance(surface) > 0.5
            WindowCompat.getInsetsController(window, detail.root).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
            window.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            ViewCompat.requestApplyInsets(detail.root)
        }
        if (!row.message.state.read) changeRows(listOf(row), StateField.READ, true)
    }

    private fun formatDetailTime(time: java.time.OffsetDateTime): String =
        time.atZoneSameInstant(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

    private fun setupSelectionToolbar() {
        val toolbar = binding.appBarDrawer.toolbar
        selectionToolbar = com.google.android.material.appbar.MaterialToolbar(toolbar.context).apply {
            minimumHeight = toolbar.minimumHeight
            setBackgroundColor(com.google.android.material.color.MaterialColors.getColor(toolbar,
                com.google.android.material.R.attr.colorPrimary))
            popupTheme = toolbar.popupTheme
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationContentDescription(R.string.personal_exit_selection)
            setNavigationOnClickListener { clearSelection() }
            visibility = View.GONE
            menu.add(0, 1, 0, R.string.personal_read).setIcon(R.drawable.ic_mark_read)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            menu.add(0, 2, 1, R.string.personal_unread)
            menu.add(0, 3, 2, R.string.personal_hide)
            setOnMenuItemClickListener { item ->
                val targets = rows.filter { it.message.id in selected }
                clearSelection()
                changeRows(targets, if (item.itemId == 3) StateField.HIDDEN else StateField.READ,
                    if (item.itemId == 3) !onlyHidden else item.itemId == 1)
                true
            }
        }
        binding.appBarDrawer.root.addView(selectionToolbar, android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun clearSelection() {
        selected.clear()
        updateSelectionToolbar()
    }

    private fun selectMessage(id: Long) {
        if (!selected.add(id)) selected.remove(id)
        updateSelectionToolbar()
    }

    private fun updateSelectionToolbar() {
        val selecting = selected.isNotEmpty()
        selectionToolbar.visibility = if (selecting) View.VISIBLE else View.GONE
        binding.appBarDrawer.toolbar.visibility = if (selecting) View.GONE else View.VISIBLE
        binding.swipeRefresh.isEnabled = !selecting
        if (selecting) {
            selectionToolbar.title = resources.getQuantityString(R.plurals.personal_selection_count, selected.size, selected.size)
            selectionToolbar.menu.findItem(3).setTitle(if (onlyHidden) R.string.personal_restore else R.string.personal_hide)
        }
        render()
    }

    private fun changeRows(targets: List<InboxRow>, field: StateField, value: Boolean) {
        val profile = profiles.active() ?: return
        val changed = targets.filter {
            when (field) {
                StateField.READ -> it.message.state.read
                StateField.HIDDEN -> it.message.state.hidden
                StateField.FAVORITE -> it.message.state.favorite
            } != value
        }
        request(profile, { _ -> changed.forEach { sync.queue(profile.cacheKey, it.message.id, field, value) } }) {
            refresh()
            if (field == StateField.HIDDEN && value && changed.isNotEmpty()) {
                Snackbar.make(binding.root, "已隐藏 ${changed.size} 条消息", Snackbar.LENGTH_LONG)
                    .setAction("撤销") {
                        if (profiles.active()?.key == profile.key) {
                            request(profile, { _ -> changed.forEach { sync.queue(profile.cacheKey, it.message.id, field, false) } }) { refresh() }
                        }
                    }.show()
            }
        }
    }

    private fun syncWorkflows() {
        val profile = profiles.active() ?: return
        if (workflowSyncRunning || profile.token.isEmpty() || rows.isEmpty()) return
        val batches = rows.map { it.message.id }.chunked(100)
        workflowSyncRunning = true
        request(profile, {
            runCatching {
                buildMap {
                    for (batch in batches) {
                        val response = Api.request(profile, "POST", "/v1/messages/workflows",
                            JSONObject().put("ids", JSONArray(batch)))
                        for (id in batch) response.optJSONObject(id.toString())?.let { put(id, TeamWorkflow.fromJson(it)) }
                    }
                }
            }.getOrDefault(emptyMap())
        }) { updates ->
            workflowSyncRunning = false
            val updated = rows.map { row ->
                val workflow = updates[row.message.id]
                if (workflow != null && workflow.version > (row.message.workflow?.version ?: -1)) {
                    row.copy(message = row.message.copy(workflow = workflow))
                } else row
            }
            if (updated != rows) {
                rows = updated
                updateOpenDetail?.invoke()
                render()
            }
        }
    }

    private fun refresh(append: Boolean = false, quiet: Boolean = false) {
        val profile = profiles.active() ?: run { binding.swipeRefresh.isRefreshing = false; return }
        if (loading || profile.token.isEmpty()) return
        val before = if (append) nextBefore ?: return else 0
        browsingHistory = append
        loading = true
        if (!quiet) binding.swipeRefresh.isRefreshing = true
        request(profile, { remote ->
            sync.refresh(profile.cacheKey, profile.personId, remote, includeHidden = true, before = before)
        }) { snapshot ->
            loading = false
            binding.swipeRefresh.isRefreshing = false
            rows = if (append) (rows + snapshot.rows).distinctBy { it.message.id } else snapshot.rows
            nextBefore = snapshot.nextBefore
            updateOpenDetail?.invoke()
            render()
            snapshot.notice?.let(::showNotice)
            if (!snapshot.offline) loadTopics(profile)
            openPendingNotification(profile)
        }
    }

    private fun openPendingNotification(profile: Profile) {
        val link = pendingLink ?: return
        val id = link.getQueryParameter("message")?.toLongOrNull() ?: return
        if (openingNotification || id <= 0 || link.getQueryParameter("account") != profile.cacheKey) return
        openingNotification = true
        request(profile, { remote -> sync.openMessage(profile.cacheKey, remote, id) }, onError = { error ->
            openingNotification = false
            if (error is ApiException && (error.status == 404 || error.status == 403)) pendingLink = null
        }) { row ->
            openingNotification = false
            pendingLink = null
            rows = (listOf(row) + rows).distinctBy { it.message.id }
            clearFilters()
            onlyHidden = row.message.state.hidden
            filter = ALL
            render()
            drawer()
            binding.messagesView.scrollToPosition(0)
            openMessage(id)
        }
    }

    private fun loadTopics(profile: Profile) {
        request(profile, { _ ->
            val items = Api.request(profile, "GET", "/v1/topics").getJSONArray("topics")
            (0 until items.length()).map { items.getJSONObject(it).let { topic -> topic.getLong("id") to topic.getString("name") } }
        }) { memberships ->
            topics = memberships
            val authorized = memberships.map { it.first }.toSet()
            rows = rows.filter { it.message.topicId in authorized }
            if (topicId != null && topicId !in authorized) {
                clearSourceFilter()
                title = getString(R.string.personal_inbox)
            }
            render()
            drawer()
        }
    }

    private fun <T> request(profile: Profile, operation: (GuardedInboxRemote) -> T, onError: (Throwable) -> Unit = {}, done: (T) -> Unit) {
        val captured = epoch
        val valid = {
            epoch == captured && profiles.active()?.let {
                it.key == profile.key && it.personId == profile.personId && it.token == profile.token
            } == true
        }
        worker.execute {
            val result = runCatching {
                if (!valid()) throw StaleSessionException()
                operation(GuardedInboxRemote(ApiInboxRemote(profile), valid))
            }
            runOnUiThread {
                if (!valid()) return@runOnUiThread
                result.fold(done) { error ->
                    onError(error)
                    loading = false
                    binding.swipeRefresh.isRefreshing = false
                    if (error is ApiException && error.status == 401) {
                        rows = emptyList(); topics = emptyList(); render(); drawer()
                        showNotice(getString(R.string.personal_expired)); login(profile)
                    } else if (error !is StaleSessionException) {
                        showNotice(getString(R.string.personal_request_failed, error.message ?: error.javaClass.simpleName))
                    }
                }
            }
        }
    }

    private fun personalActionLabels(row: InboxRow): List<Int> {
        val state = row.message.state
        return listOf(
            if (state.read) R.string.personal_unread else R.string.personal_read,
            if (state.favorite) R.string.personal_unfavorite else R.string.personal_favorite,
            if (state.hidden) R.string.personal_restore else R.string.personal_hide,
            R.string.personal_copy,
        )
    }

    private fun performPersonalAction(row: InboxRow, index: Int) {
        val state = row.message.state
        when (index) {
            0 -> changeRows(listOf(row), StateField.READ, !state.read)
            1 -> changeRows(listOf(row), StateField.FAVORITE, !state.favorite)
            2 -> changeRows(listOf(row), StateField.HIDDEN, !state.hidden)
            3 -> copy(row.message.body)
        }
    }

    private fun actions(row: InboxRow, anchor: View) {
        if (profiles.active() == null) return
        androidx.appcompat.widget.PopupMenu(this, anchor, android.view.Gravity.END).apply {
            if (row.message.workflow != null) menu.add(Menu.NONE, 4, 0, R.string.personal_workflow_change)
            personalActionLabels(row).forEachIndexed { index, label -> menu.add(Menu.NONE, index, index + 1, label) }
            setOnMenuItemClickListener {
                if (it.itemId == 4) chooseWorkflow(row) else performPersonalAction(row, it.itemId)
                true
            }
        }.show()
    }

    private fun chooseWorkflow(row: InboxRow) {
        val profile = profiles.active() ?: return
        val current = row.message.workflow ?: return
        val options = workflowStatuses.filter { it != current.status }
        MaterialAlertDialogBuilder(this).setTitle(R.string.personal_workflow_change)
            .setItems(options.map(::workflowLabel).toTypedArray()) { _, index ->
                val body = JSONObject().put("status", options[index]).put("expected_version", current.version)
                request(profile, {
                    try {
                        com.zgotify.app.TeamWorkflow.fromJson(
                            Api.request(profile, "PATCH", "/v1/messages/${row.message.id}/workflow", body))
                    } catch (error: ApiException) {
                        if (error.status == 409) null else throw error
                    }
                }) { workflow ->
                    if (workflow == null) {
                        showNotice(getString(R.string.personal_workflow_conflict))
                        refresh()
                    } else {
                        rows = rows.map {
                            if (it.message.id == row.message.id) it.copy(message = it.message.copy(workflow = workflow)) else it
                        }
                        updateOpenDetail?.invoke()
                        render()
                    }
                }
            }.setNegativeButton(R.string.personal_cancel, null).show()
    }

    private fun chooseAccount() {
        val activeKey = profiles.active()?.key
        val accounts = profiles.all().sortedByDescending { it.key == activeKey }
        val list = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val scroll = android.widget.ScrollView(this).apply { addView(list) }
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.personal_accounts)
            .setView(scroll).setPositiveButton(R.string.personal_add_account_button) { _, _ -> login(null) }
            .create()
        accounts.forEach { account ->
            val row = com.github.gotify.databinding.PersonalAccountItemBinding.inflate(layoutInflater, list, false)
            val current = account.key == activeKey
            row.accountName.text = account.username
            row.accountStatus.text = if (BackgroundNotifications.connected(this, account)) "已连接" else "离线"
            row.accountServer.text = account.server
            row.accountSwitch.setText(if (current) R.string.personal_current else R.string.personal_switch)
            if (current) row.accountSwitch.setTypeface(row.accountSwitch.typeface, android.graphics.Typeface.BOLD)
            if (!current) row.accountSelect.setOnClickListener {
                dialog.dismiss()
                epoch++; loading = false; rows = emptyList(); topics = emptyList(); nextBefore = null
                clearFilters(); filter = ALL; pendingLink = null
                title = getString(R.string.personal_inbox)
                profiles.select(account); drawer(); render()
                if (account.token.isEmpty()) login(account) else refresh()
            }
            row.accountMore.contentDescription = getString(R.string.personal_account_actions, account.username)
            row.accountMore.setOnClickListener { anchor ->
                androidx.appcompat.widget.PopupMenu(this, anchor, android.view.Gravity.END).apply {
                    menu.add(0, 1, 0, R.string.personal_edit_account)
                    val remove = android.text.SpannableString(getString(R.string.personal_remove_from_device))
                    remove.setSpan(android.text.style.ForegroundColorSpan(
                        com.google.android.material.color.MaterialColors.getColor(anchor, com.google.android.material.R.attr.colorError)
                    ), 0, remove.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    menu.add(0, 2, 2, remove)
                    setOnMenuItemClickListener { item ->
                        dialog.dismiss()
                        when (item.itemId) {
                            1 -> login(account, editing = true)
                            2 -> confirmRemove(account)
                        }
                        true
                    }
                }.show()
            }
            list.addView(row.root)
        }
        dialog.show()
    }

    private fun login(previous: Profile?, editing: Boolean = false) {
        if (loginDialog?.isShowing == true) return
        val form = PersonalLoginBinding.inflate(layoutInflater)
        form.server.setText(previous?.server.orEmpty())
        form.username.setText(previous?.username.orEmpty())
        if (editing) {
            form.server.isFocusable = false
            form.username.isFocusable = false
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (editing) R.string.personal_edit_account else R.string.personal_login)
            .setView(form.root).setPositiveButton(if (editing) R.string.personal_save_and_sign_in else R.string.personal_sign_in, null)
            .setNegativeButton(R.string.personal_cancel, null).create()
        loginDialog = dialog
        dialog.setOnDismissListener {
            if (loginDialog === dialog) loginDialog = null
        }
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val server = runCatching { Api.normalizeServer(form.server.text.toString()) }.getOrElse {
                    form.server.error = it.message; return@setOnClickListener
                }
                val username = form.username.text.toString().trim()
                val body = JSONObject().put("username", username)
                    .put("password", form.password.text.toString()).put("device_name", Build.MODEL)
                val button = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                button.isEnabled = false
                worker.execute {
                    val result = runCatching {
                        val profile = Api.login(Profile(server, username, ""), body)
                        if (loginDialog !== dialog) {
                            Api.request(profile, "DELETE", "/v1/session")
                            throw StaleSessionException()
                        }
                        profiles.save(profile)
                        profile
                    }
                    runOnUiThread {
                        if (loginDialog !== dialog || !dialog.isShowing) return@runOnUiThread
                        button.isEnabled = true
                        result.fold({
                            dialog.dismiss(); epoch++; loading = false; rows = emptyList(); topics = emptyList()
                            nextBefore = null; clearFilters(); filter = ALL
                            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                                drawer(); render(); refresh(); BackgroundNotifications.ensure(this, true)
                                offerReception()
                            } else {
                                offerReceptionAfterLogin = true
                            }
                        }, { form.password.error = getString(R.string.personal_login_failed, it.message) })
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmRemove(profile: Profile) {
        val captured = epoch
        worker.execute {
            val count = sync.pendingRows(profile.cacheKey).size
            runOnUiThread {
                if (epoch != captured || isFinishing) return@runOnUiThread
                removeDialog(profile, count)
            }
        }
    }

    private fun removeDialog(profile: Profile, pendingCount: Int) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.personal_remove_title, profile.username))
            .setMessage(getString(R.string.personal_remove_description) +
                if (pendingCount > 0) getString(R.string.personal_remove_pending, pendingCount) else "")
            .setPositiveButton(R.string.personal_remove) { _, _ ->
                epoch++; loading = false
                worker.execute {
                    val revoked = runCatching { Api.request(profile, "DELETE", "/v1/session") }
                        .fold({ true }, { it is ApiException && it.status == 401 })
                    cache.clear(profile.cacheKey)
                    synchronized(ProfileStore.accountLock) {
                        profiles.remove(profile)
                        BackgroundNotifications.clear(this, profile)
                    }
                    BackgroundNotifications.ensure(applicationContext, true)
                    if (profiles.all().isEmpty()) stopService(Intent(this, com.zgotify.app.NotificationReceiverService::class.java))
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        epoch++; loading = false; rows = emptyList(); topics = emptyList(); nextBefore = null
                        clearFilters(); filter = ALL; title = getString(R.string.personal_inbox)
                        pendingLink = null; drawer(); render()
                        if (!revoked) showNotice("已从此设备移除，远端会话撤销待服务端到期")
                        if (profiles.active() == null) login(null) else refresh()
                    }
                }
            }.setNegativeButton(R.string.personal_cancel, null).show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setTextColor(
            com.google.android.material.color.MaterialColors.getColor(dialog.window!!.decorView, com.google.android.material.R.attr.colorError)
        )
    }

    private val personalSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            epoch++
            loading = false
            binding.swipeRefresh.isRefreshing = false
            rows = emptyList()
            topics = emptyList()
            nextBefore = null
            clearFilters()
            filter = ALL
            title = getString(R.string.personal_inbox)
            drawer()
            render()
            BackgroundNotifications.ensure(applicationContext, true)
            showNotice(getString(R.string.personal_password_changed))
            profiles.active()?.let { login(it) }
        }
    }

    private fun settings() {
        personalSettings.launch(Intent(this, PersonalSettingsActivity::class.java))
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, REFRESH, 0, R.string.personal_refresh).setIcon(R.drawable.ic_refresh)
            .apply {
                icon?.mutate()?.setTint(com.google.android.material.color.MaterialColors.getColor(
                    binding.appBarDrawer.toolbar, com.google.android.material.R.attr.colorOnPrimary
                ))
                setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            }
        menu.add(0, MORE, 1, R.string.personal_more).isEnabled = nextBefore != null && !loading
        menu.add(0, BACKGROUND, 2, R.string.personal_background).apply {
            isCheckable = true; isChecked = BackgroundNotifications.enabled(this@PersonalMessagesActivity)
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            REFRESH -> refresh()
            MORE -> refresh(append = true)
            BACKGROUND -> {
                if (!BackgroundNotifications.enabled(this)) enableReception()
                else BackgroundNotifications.setEnabled(this, false)
                invalidateOptionsMenu()
            }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun copy(value: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("zgotify", value))
    }

    private fun showNotice(text: String) { Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG).show() }

    private companion object {
        val worker = Executors.newSingleThreadExecutor()
        const val ALL = 1
        const val FAVORITES = 3
        const val SETTINGS = 6
        const val REFRESH = 10
        const val MORE = 11
        const val BACKGROUND = 12
    }
}
