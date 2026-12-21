package app.flexdroid.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.highcapable.yukihookapi.YukiHook
import app.flexdroid.BuildConfig
import app.flexdroid.R
import app.flexdroid.data.Cloud
import app.flexdroid.data.PatchStore
import app.flexdroid.data.Prefs
import app.flexdroid.data.ScopeHelper
import app.flexdroid.data.Updater
import app.flexdroid.dex.DexRepo
import app.flexdroid.model.Patch
import app.flexdroid.model.Shared
import java.util.UUID

/** Home, with three tabs: the patches as a grid of cards, the live log and the settings. */
class MainActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(Themes.wrap(newBase))

    private lateinit var header: TextView
    private lateinit var pagePatches: View
    private lateinit var pageLog: View
    private lateinit var pageSettings: View
    private lateinit var log: LogPanel
    private lateinit var pageDash: View
    private lateinit var dash: DashPanel
    private lateinit var pageCloud: View
    private lateinit var cloud: CloudPanel
    private var currentTab = R.id.tab_patches
    private var query = ""

    private lateinit var list: RecyclerView
    private lateinit var createButton: View
    private lateinit var homeEmpty: View
    private lateinit var divider: DividerItemDecoration

    /** Which of the two looks the list has now; null before the first setup. */
    private var gridShown: Boolean? = null

    /** Writes every patch to a file the user chooses. */
    private val saveBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        val patches = PatchStore.all()
        val done = runCatching {
            contentResolver.openOutputStream(uri)!!.use { it.write(app.flexdroid.data.Backup.export(this, patches).toByteArray()) }
        }
        val text = if (done.isSuccess) getString(R.string.backup_exported, patches.size) else getString(R.string.backup_failed)
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    /**
     * Reads the .json files chosen by the user. Each file holds one patch or a list of
     * patches. A single patch is added at once; with more, the user picks which to import.
     */
    private val openImport = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        importFiles(uris, fromOutside = false)
    }

    /**
     * A .json opened with FlexDroid from another app ("Open with" in a chat or a file manager).
     * What comes in this way starts switched off: the user looks at it before it runs.
     */
    private fun importFromIntent(intent: Intent?) {
        if (intent == null) return
        val uris = when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(
                @Suppress("DEPRECATION") intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
            )
            else -> emptyList()
        }
        // Handled once: turning the screen must not import it again.
        intent.action = Intent.ACTION_MAIN
        intent.data = null
        if (uris.isNotEmpty()) importFiles(uris, fromOutside = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        importFromIntent(intent)
    }

    private fun importFiles(uris: List<android.net.Uri>, fromOutside: Boolean) {
        if (uris.isEmpty()) return
        val single = ArrayList<Patch>()
        val listed = ArrayList<Patch>()
        var settingsRestored = false
        for (uri in uris) {
            val text = runCatching {
                contentResolver.openInputStream(uri)!!.use { input ->
                    // A patch file is small; anything huge is some other file.
                    val bytes = input.readNBytes(MAX_IMPORT_BYTES + 1)
                    if (bytes.size > MAX_IMPORT_BYTES) "" else bytes.toString(Charsets.UTF_8)
                }
            }.getOrDefault("").trim().removePrefix("\uFEFF")
            // A whole backup: its patches are offered like a list, its settings come back at once.
            val backup = if (fromOutside) null else app.flexdroid.data.Backup.patches(text)
            if (backup != null) {
                listed += backup
                if (app.flexdroid.data.Backup.restoreSettings(this, text)) settingsRestored = true
                continue
            }
            runCatching {
                if (text.startsWith("[")) {
                    listed += Patch.listFromJson(text)
                } else {
                    // A patch shared on its own gets a new id, so it never replaces another one.
                    Patch.importFromJson(text, UUID.randomUUID().toString())?.let { single += it }
                }
            }
        }
        val off: (Patch) -> Patch = { if (fromOutside) it.copy(enabled = false) else it }
        val found = single.map(off) + listed.map(off)
        if (settingsRestored) Toast.makeText(this, R.string.backup_settings_restored, Toast.LENGTH_LONG).show()
        when {
            found.isEmpty() && settingsRestored -> recreate()
            found.isEmpty() -> Toast.makeText(this, R.string.import_failed, Toast.LENGTH_LONG).show()
            found.size == 1 && listed.isEmpty() -> {
                PatchStore.put(found[0])
                openPatch(found[0].id)
            }
            else -> pickImports(found)
        }
    }

    /** Lets the user tick which of the patches found in the files come in. */
    private fun pickImports(found: List<Patch>) {
        val labels = found.map { patch ->
            val replaces = PatchStore.get(patch.id) != null
            patch.name + "\n" + Apps.label(this, patch.packageName) + " · " +
                getString(R.string.unit_count, patch.units.size) +
                if (replaces) " · " + getString(R.string.import_replaces) else ""
        }.toTypedArray()
        val chosen = BooleanArray(found.size) { true }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_pick_title)
            .setMultiChoiceItems(labels, chosen) { _, which, checked -> chosen[which] = checked }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.import_pick_ok) { _, _ ->
                val picked = found.filterIndexed { index, _ -> chosen[index] }
                picked.forEach { PatchStore.put(it) }
                refresh()
                if (picked.isNotEmpty()) {
                    Toast.makeText(this, getString(R.string.backup_imported, picked.size), Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun createPatch() = pickApp.launch(Intent(this, AppPickerActivity::class.java))

    private fun toggle(patch: Patch, checked: Boolean) {
        PatchStore.put(patch.copy(enabled = checked))
        // A running app picks the change up by itself, unless the patch says it needs a restart.
        if (Prefs.autoRestart(this) || patch.needsRestart) Restarter.restart(this, patch.packageName, onlyIfRunning = true)
        // Posted so the list is not rebuilt while the switch is still animating.
        header.post { refresh() }
    }

    /** The default look: one line per patch with its switch, as in a table. */
    private val rowAdapter: RowAdapter = RowAdapter(
        onClick = { row -> openPatch((row.payload as Patch).id) },
        onLongClick = { row -> confirmDelete(row.payload as Patch) },
        onToggle = { row, checked -> toggle(row.payload as Patch, checked) },
        // While searching only part of the list is shown, so the order cannot be changed.
        onIconHold = { holder -> if (query.isEmpty()) patchDrag.startDrag(holder) }
    )

    /** Hold a patch by its app icon and drag it to change the order, for example to the top. */
    private val patchDrag: androidx.recyclerview.widget.ItemTouchHelper = androidx.recyclerview.widget.ItemTouchHelper(
        object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
            androidx.recyclerview.widget.ItemTouchHelper.UP or androidx.recyclerview.widget.ItemTouchHelper.DOWN,
            androidx.recyclerview.widget.ItemTouchHelper.LEFT
        ) {
            private val band = DeleteBand()

            private fun patchAt(viewHolder: RecyclerView.ViewHolder): Patch? =
                rowAdapter.current.getOrNull(viewHolder.bindingAdapterPosition)?.payload as? Patch

            /** Only patches can be swiped away, and only on the list that shows them. */
            override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int =
                if (recyclerView.adapter === rowAdapter && patchAt(viewHolder) != null) {
                    super.getSwipeDirs(recyclerView, viewHolder)
                } else 0

            /** The red band with "Delete" that Flex shows behind a patch pulled to the left. */
            override fun onChildDraw(
                canvas: android.graphics.Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                if (actionState == androidx.recyclerview.widget.ItemTouchHelper.ACTION_STATE_SWIPE) {
                    band.draw(canvas, viewHolder.itemView, dX)
                }
                super.onChildDraw(canvas, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            }

            override fun isLongPressDragEnabled() = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                rowAdapter.move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val patch = patchAt(viewHolder)
                if (patch == null) refresh() else confirmDelete(patch)
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                PatchStore.reorder(rowAdapter.current.mapNotNull { (it.payload as? Patch)?.id })
            }
        }
    )

    private val pickApp = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val packageName = result.data?.getStringExtra(Extras.PACKAGE)
        if (result.resultCode == RESULT_OK && packageName != null) {
            if (packageName == Shared.SYSTEM) warnSystem { askName(packageName) } else askName(packageName)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Opened from a .json file in another app: import it once the screen is up.
        if (savedInstanceState == null) window.decorView.post { if (!isDestroyed) importFromIntent(intent) }
        // News from followed accounts: looked for now and a few times a day in the background.
        app.flexdroid.data.Follows.schedule(this)
        applicationContext.let { context -> Bg.run({ app.flexdroid.data.Follows.check(context) }) { } }
        // This screen has no toolbar: the system bars take the colours of what touches them.
        window.statusBarColor = getColor(R.color.background)
        window.navigationBarColor = getColor(R.color.bar)

        header = findViewById(R.id.header)
        pagePatches = findViewById(R.id.page_patches)
        pageLog = findViewById(R.id.page_log)
        pageSettings = findViewById(R.id.page_settings)
        pageCloud = findViewById(R.id.page_cloud)
        cloud = CloudPanel(
            this, findViewById(R.id.cloud_list), findViewById(R.id.cloud_status), findViewById(R.id.cloud_search),
            findViewById(R.id.cloud_filters)
        )
        findViewById<View>(R.id.cloud_refresh).setOnClickListener { cloud.refresh() }

        list = findViewById(R.id.list)
        homeEmpty = findViewById(R.id.home_empty)
        createButton = findViewById(R.id.create)
        createButton.setOnClickListener { createPatch() }
        findViewById<View>(R.id.create_plus).setOnClickListener { createPatch() }
        patchDrag.attachToRecyclerView(list)
        divider = DividerItemDecoration(this, DividerItemDecoration.VERTICAL)
        getDrawable(R.drawable.divider)?.let { divider.setDrawable(it) }
        list.clipToOutline = true

        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty().trim()
                refresh()
            }
        })

        log = LogPanel(this, findViewById(R.id.log_list), findViewById(R.id.log_status))
        findViewById<View>(R.id.log_clear).setOnClickListener { log.clear() }
        val copyLog = findViewById<View>(R.id.log_copy)
        copyLog.setOnClickListener {
            Toast.makeText(this, if (log.copy()) R.string.log_copied else R.string.log_nothing, Toast.LENGTH_SHORT).show()
        }
        // Held: the log goes to another app as text, for when it is too long to paste.
        copyLog.setOnLongClickListener {
            val text = log.text()
            if (text.isEmpty()) Toast.makeText(this, R.string.log_nothing, Toast.LENGTH_SHORT).show()
            else startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), getString(R.string.log_copy)
                )
            )
            true
        }
        buildSettings(findViewById(R.id.settings_content))
        pageDash = findViewById(R.id.page_dash)
        dash = DashPanel(
            this, findViewById(R.id.dash_segments), findViewById(R.id.dash_body), pageSettings, pageLog, log,
            buildAccount = { card -> buildAccount(card) },
            checkUpdate = { checkUpdate(silent = false) },
            processApps = { pickProcess.launch(Intent(this, AppPickerActivity::class.java)) },
            processFrameworks = { pickFrameworks.launch(Intent(this, AppPickerActivity::class.java)) }
        )
        savedInstanceState?.getInt(STATE_DASH, DashPanel.UPDATES)?.let { dash.select(it) }

        // Real LiquidGlassTabBar: same three destinations, no extra layer over the pages.
        val tabIds = intArrayOf(R.id.tab_patches, R.id.tab_cloud, R.id.tab_dash)
        val glassTabs = findViewById<com.example.liquidglass.LiquidGlassTabBar>(R.id.tabs)
        // v2.0.11: TabBar has setEnableBackdropBlur(), not backdropSource/enableDynamicBackground
        // (those belong to LiquidGlassView). Invalid properties made assembleDebug fail.
        glassTabs.setEnableBackdropBlur(true)
        glassTabs.onTabSelected = { index -> showTab(tabIds.getOrElse(index) { R.id.tab_patches }) }

        // Back leaves an app's patches in the cloud tab before it leaves the app.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab == R.id.tab_cloud && cloud.back()) return
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        // Changing the language recreates the screen: come back to the tab that was open.
        savedInstanceState?.getInt(STATE_TAB, 0)?.takeIf { it != 0 }?.let { saved ->
            showTab(saved)
            glassTabs.selectedIndex = tabIds.indexOf(saved).coerceAtLeast(0)
        }

        if (Prefs.autoUpdate(this) &&
            System.currentTimeMillis() - Prefs.lastUpdateCheck(this) > 6 * 60 * 60 * 1000L
        ) checkUpdate(silent = true)

        showStatus(false)
        YukiHook.Status.observeFrameworkService(lifecycle) { available ->
            runOnUiThread { showStatus(available) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, currentTab)
        outState.putInt(STATE_DASH, dash.mode)
    }

    private fun showTab(id: Int) {
        currentTab = id
        pagePatches.visibility = if (id == R.id.tab_patches) View.VISIBLE else View.GONE
        pageDash.visibility = if (id == R.id.tab_dash) View.VISIBLE else View.GONE
        pageCloud.visibility = if (id == R.id.tab_cloud) View.VISIBLE else View.GONE
        if (id == R.id.tab_cloud) cloud.open()
        dash.shown(id == R.id.tab_dash)
    }

    private fun showStatus(active: Boolean) {
        val status = getString(if (active) R.string.status_active else R.string.status_inactive)
        header.text = status + "\n" + getString(R.string.version, BuildConfig.VERSION_NAME)
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (currentTab == R.id.tab_dash) dash.shown(true)
        // Coming back from a cloud patch: show what changed there.
        if (currentTab == R.id.tab_cloud) cloud.open()
    }

    override fun onPause() {
        super.onPause()
        log.stop()
    }

    private fun refresh() {
        val visible = PatchStore.all().filter { patch ->
            query.isEmpty() || patch.name.contains(query, true) ||
                patch.packageName.contains(query, true) ||
                Apps.label(this, patch.packageName).contains(query, true)
        }
        if (gridShown != false) {
            gridShown = false
            list.layoutManager = LinearLayoutManager(this)
            list.adapter = rowAdapter
            list.setBackgroundResource(R.drawable.bg_group)
            list.addItemDecoration(divider)
            createButton.visibility = View.GONE
        }
        run {
            // A row caught half swiped when the list is redrawn would stay pushed aside.
            patchDrag.attachToRecyclerView(null)
            patchDrag.attachToRecyclerView(list)
            rowAdapter.submit(visible.map { patch ->
                Row(
                    overline = Apps.label(this, patch.packageName),
                    title = patch.name,
                    // As in Flex, who made the patch stands under its name.
                    subtitle = patch.author.trim().ifEmpty { null },
                    iconPackage = patch.packageName,
                    checked = patch.enabled,
                    highlight = patch.enabled,
                    payload = patch
                )
            })
            homeEmpty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    /** A wrong patch in the system can stop the device from starting, so say it first. */
    private fun warnSystem(proceed: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.system_warning_title)
            .setMessage(R.string.system_warning)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.system_warning_ok) { _, _ -> proceed() }
            .show()
    }

    private fun askName(packageName: String) {
        val input = EditText(this).apply {
            setText(getString(R.string.patch_default_name, Apps.label(this@MainActivity, packageName)))
            setSingleLine()
            selectAll()
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = dp(20)
            setPadding(margin, margin / 2, margin, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.patch_name)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = input.text.toString().trim().ifEmpty { packageName }
                val patch = Patch(
                    UUID.randomUUID().toString(), name, packageName, author = Prefs.author(this)
                )
                PatchStore.put(patch)
                // Best effort: LSPosed asks the user to confirm the new scope.
                if (ScopeHelper.isInScope(packageName) == false) {
                    ScopeHelper.request(packageName) { _, _ -> }
                }
                openPatch(patch.id)
            }
            .show()
    }

    private fun confirmDelete(patch: Patch) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_patch_title)
            .setMessage(getString(R.string.delete_patch_message, patch.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> PatchStore.delete(patch.id) }
            // Also puts back a row that was swiped away and then kept.
            .setOnDismissListener { refresh() }
            .show()
    }

    private fun buildSettings(content: LinearLayout) {
        fun card(): LinearLayout {
            val card = LinearLayout(this)
            card.orientation = LinearLayout.VERTICAL
            card.setBackgroundResource(R.drawable.bg_card)
            card.setPadding(dp(16), dp(16), dp(16), dp(16))
            content.addView(card, matchWidth(16))
            return card
        }

        fun note(parent: LinearLayout, text: Int) {
            val view = TextView(this)
            view.setText(text)
            view.textSize = 13f
            view.setTextColor(getColor(R.color.hint_text))
            parent.addView(view, matchWidth(6))
        }

        val restart = card()
        val restartSwitch = MaterialSwitch(this).apply {
            setText(R.string.setting_auto_restart)
            textSize = 16f
            isChecked = Prefs.autoRestart(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setAutoRestart(this@MainActivity, checked) }
        }
        restart.addView(restartSwitch, matchWidth(0))
        note(restart, R.string.setting_auto_restart_help)

        val theme = card()
        val themeLabel = TextView(this)
        themeLabel.setText(R.string.setting_theme)
        themeLabel.textSize = 16f
        theme.addView(themeLabel, matchWidth(0))
        val themeNow = Themes.current(this)
        val themeButton = MaterialButton(this)
        themeButton.setText(themeNow.label)
        themeButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.setting_theme)
                .setSingleChoiceItems(
                    Themes.all.map { getString(it.label) }.toTypedArray(), Themes.all.indexOf(themeNow)
                ) { dialog, which ->
                    dialog.dismiss()
                    if (Themes.all[which] !== themeNow) {
                        Themes.choose(this, Themes.all[which])
                        // The screen is built again on the new colours.
                        recreate()
                    }
                }
                .show()
        }
        theme.addView(themeButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        fun choice(label: Int, now: String, names: List<CharSequence>, selected: Int, onChosen: (Int) -> Unit) {
            val title = TextView(this)
            title.setText(label)
            title.textSize = 16f
            title.setPadding(0, dp(14), 0, 0)
            theme.addView(title, matchWidth(0))
            val button = MaterialButton(this)
            button.text = now
            button.setOnClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle(label)
                    .setSingleChoiceItems(names.toTypedArray(), selected) { dialog, which ->
                        dialog.dismiss()
                        if (which != selected) {
                            onChosen(which)
                            // The screen is built again on the new look.
                            recreate()
                        }
                    }
                    .show()
            }
            theme.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        val accentNow = Themes.accent(this)
        choice(
            R.string.setting_accent, getString(accentNow.label),
            Themes.accents.map { accent ->
                // Each name is written in its own colour.
                android.text.SpannableString("● " + getString(accent.label)).apply {
                    if (accent.color != 0) setSpan(
                        android.text.style.ForegroundColorSpan(accent.color), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            },
            Themes.accents.indexOf(accentNow)
        ) { Themes.chooseAccent(this, Themes.accents[it]) }
        val sizeNames = listOf(R.string.text_small, R.string.text_normal, R.string.text_large, R.string.text_larger).map { getString(it) }
        val sizeNow = Themes.textSizes.indexOf(Themes.textSize(this)).takeIf { it >= 0 } ?: 1
        choice(R.string.setting_text_size, sizeNames[sizeNow], sizeNames, sizeNow) { Themes.chooseTextSize(this, Themes.textSizes[it]) }

        val language = card()
        val tags = listOf("", "pt", "en", "es")
        val names = arrayOf(getString(R.string.language_system), "Português", "English", "Español")
        val chosen = AppCompatDelegate.getApplicationLocales().get(0)?.language.orEmpty()
        val selected = tags.indexOf(chosen).coerceAtLeast(0)
        val languageLabel = TextView(this)
        languageLabel.setText(R.string.setting_language)
        languageLabel.textSize = 16f
        language.addView(languageLabel, matchWidth(0))
        val languageButton = MaterialButton(this)
        languageButton.text = names[selected]
        languageButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.setting_language)
                .setSingleChoiceItems(names, selected) { dialog, which ->
                    dialog.dismiss()
                    val locales = if (tags[which].isEmpty()) LocaleListCompat.getEmptyLocaleList()
                    else LocaleListCompat.forLanguageTags(tags[which])
                    AppCompatDelegate.setApplicationLocales(locales)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        language.addView(languageButton, matchWidth(8))

        val update = card()
        val updateSwitch = MaterialSwitch(this).apply {
            setText(R.string.setting_update)
            textSize = 16f
            isChecked = Prefs.autoUpdate(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setAutoUpdate(this@MainActivity, checked) }
        }
        update.addView(updateSwitch, matchWidth(0))
        note(update, R.string.setting_update_help)
        val updateButton = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        updateButton.setText(R.string.update_check)
        updateButton.setOnClickListener { checkUpdate(silent = false) }
        update.addView(updateButton, matchWidth(8))
        val historyButton = MaterialButton(this, null, android.R.attr.borderlessButtonStyle)
        historyButton.setText(R.string.update_history)
        historyButton.setOnClickListener { showHistory() }
        update.addView(historyButton, matchWidth(0))

        val author = card()
        val authorLabel = TextView(this)
        authorLabel.setText(R.string.setting_author)
        authorLabel.textSize = 16f
        author.addView(authorLabel, matchWidth(0))
        val authorInput = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_field)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setSingleLine()
            setText(Prefs.author(this@MainActivity))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) =
                    Prefs.setAuthor(this@MainActivity, s?.toString().orEmpty().trim())
            })
        }
        author.addView(authorInput, matchWidth(8))
        note(author, R.string.setting_author_help)

        val tools = card()
        val importButton = MaterialButton(this)
        importButton.setText(R.string.import_patch)
        importButton.setOnClickListener { importPatch() }
        tools.addView(importButton, matchWidth(0))
        val exportAll = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        exportAll.setText(R.string.backup_export)
        exportAll.setOnClickListener { saveBackup.launch("flexdroid-backup.json") }
        tools.addView(exportAll, matchWidth(8))
        note(tools, R.string.backup_help)
        val forget = MaterialButton(this)
        forget.setText(R.string.setting_forget)
        forget.setOnClickListener {
            DexRepo.forgetAll(applicationContext)
            Toast.makeText(this, R.string.setting_forget_done, Toast.LENGTH_SHORT).show()
        }
        tools.addView(forget, matchWidth(8))
        note(tools, R.string.setting_forget_help)
    }

    /**
     * The account used to publish patches. Signed out: e-mail, password and the three
     * actions. Signed in: who is signed in and a way out.
     */
    private var accountCard: LinearLayout? = null

    /** Dash > Debug > Process apps: reads an app's classes again, as after an update of the app. */
    private val pickProcess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        processPicked(result, withFrameworks = false)
    }

    /** Dash > Debug > Process app frameworks: also reads the shared libraries the app links against. */
    private val pickFrameworks = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        processPicked(result, withFrameworks = true)
    }

    private fun processPicked(result: androidx.activity.result.ActivityResult, withFrameworks: Boolean) {
        val packageName = result.data?.getStringExtra(Extras.PACKAGE)
        if (result.resultCode != RESULT_OK || packageName == null || packageName == Shared.SYSTEM) return
        val appContext = applicationContext
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle(Apps.label(this, packageName))
            .setMessage(getString(R.string.dash_processing, 0, 0))
            .setCancelable(false)
            .show()
        Bg.run({
            app.flexdroid.dex.DexRepo.process(appContext, packageName, withFrameworks) { done, total ->
                runOnUiThread { if (progress.isShowing) progress.setMessage(getString(R.string.dash_processing, done, total)) }
            }
        }) { done ->
            if (isDestroyed) return@run
            progress.dismiss()
            Toast.makeText(
                this,
                done.getOrNull()?.let { getString(R.string.dash_processed, it) } ?: done.exceptionOrNull().toString(),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** A picture chosen for the profile: cut square, made small and sent to the cloud. */
    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        val appContext = applicationContext
        val uid = Cloud.uid(this) ?: return@registerForActivityResult
        Toast.makeText(this, R.string.cloud_loading, Toast.LENGTH_SHORT).show()
        Bg.run({
            val source = contentResolver.openInputStream(uri).use { android.graphics.BitmapFactory.decodeStream(it) }
                ?: throw java.io.IOException("not a picture")
            val side = minOf(source.width, source.height)
            val square = android.graphics.Bitmap.createBitmap(
                source, (source.width - side) / 2, (source.height - side) / 2, side, side
            )
            val small = android.graphics.Bitmap.createScaledBitmap(square, 128, 128, true)
            val bytes = java.io.ByteArrayOutputStream()
            small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, bytes)
            val encoded = android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP)
            Cloud.setAvatar(appContext, encoded)
            java.io.File(filesDir, "avatar_$uid").writeText(encoded)
        }) { done ->
            if (isDestroyed) return@run
            if (done.isSuccess) accountCard?.let { buildAccount(it) }
            else Toast.makeText(this, CloudText.of(this, done.exceptionOrNull()), Toast.LENGTH_LONG).show()
        }
    }

    private fun buildAccount(card: LinearLayout) {
        accountCard = card
        card.removeAllViews()
        fun label(text: CharSequence, size: Float, color: Int? = null): TextView {
            val view = TextView(this)
            view.text = text
            view.textSize = size
            if (color != null) view.setTextColor(color)
            return view
        }

        val email = Cloud.email(this)
        if (email != null) {
            card.addView(label(getString(R.string.account_title), 16f), matchWidth(0))
            card.addView(label(email, 14f, getColor(R.color.accent)), matchWidth(4))
            val appContext = applicationContext
            val state = label("", 13f, getColor(R.color.hint_text))

            /** Runs one account call; redraws the card when it works, says why when it does not. */
            fun call(doneText: Int?, work: () -> Unit) {
                state.setText(R.string.cloud_loading)
                Bg.run(work) { result ->
                    if (isDestroyed) return@run
                    when {
                        result.isFailure -> state.text = CloudText.of(this, result.exceptionOrNull())
                        doneText != null -> state.setText(doneText)
                        else -> buildAccount(card)
                    }
                }
            }

            if (!Cloud.verified(this)) {
                // Step 1: the e-mail has to be confirmed before anything can be published.
                state.text = getString(R.string.account_unverified, email)
                card.addView(state, matchWidth(6))
                val check = MaterialButton(this)
                check.setText(R.string.account_check_verified)
                check.setOnClickListener {
                    call(null) {
                        Cloud.refreshProfile(appContext)
                        if (!Cloud.verified(appContext)) throw Cloud.CloudException(Cloud.NOT_VERIFIED)
                    }
                }
                card.addView(check, matchWidth(8))
                val resend = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                resend.setText(R.string.account_resend)
                resend.setOnClickListener { call(R.string.account_resent) { Cloud.sendVerification(appContext) } }
                card.addView(resend, matchWidth(4))
            } else if (Cloud.name(this).isEmpty()) {
                // Step 2: the name shown on everything this account publishes.
                val nameInput = EditText(this).apply {
                    setBackgroundResource(R.drawable.bg_field)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setSingleLine()
                    setHint(R.string.account_name_hint)
                    setText(Prefs.author(this@MainActivity))
                }
                card.addView(nameInput, matchWidth(8))
                state.setText(R.string.account_name_help)
                card.addView(state, matchWidth(6))
                val choose = MaterialButton(this)
                choose.setText(R.string.account_name_choose)
                choose.setOnClickListener {
                    val wanted = nameInput.text.toString().trim()
                    call(null) { Cloud.claimName(appContext, wanted) }
                }
                card.addView(choose, matchWidth(8))
            } else {
                // Laid out as Flex's User page: the picture and the name, then the profile rows.
                card.removeAllViews()
                val uid = Cloud.uid(this).orEmpty()
                val photo = android.widget.ImageView(this)
                photo.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                photo.clipToOutline = true
                photo.outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) =
                        outline.setOval(0, 0, view.width, view.height)
                }
                val ring = android.graphics.drawable.GradientDrawable()
                ring.shape = android.graphics.drawable.GradientDrawable.OVAL
                ring.setStroke(dp(2), getColor(R.color.accent))
                val plus = label("+", 40f, getColor(R.color.accent))
                plus.gravity = android.view.Gravity.CENTER
                plus.background = ring
                val holder = android.widget.FrameLayout(this)
                holder.addView(plus, android.widget.FrameLayout.LayoutParams(dp(88), dp(88)))
                holder.addView(photo, android.widget.FrameLayout.LayoutParams(dp(88), dp(88)))
                holder.setOnClickListener { pickPhoto.launch("image/*") }
                val centered = LinearLayout.LayoutParams(dp(88), dp(88))
                centered.gravity = android.view.Gravity.CENTER_HORIZONTAL
                centered.topMargin = dp(8)
                card.addView(holder, centered)
                fun show(encoded: String?) {
                    val bytes = runCatching { android.util.Base64.decode(encoded.orEmpty(), android.util.Base64.DEFAULT) }.getOrNull()
                    val bitmap = bytes?.takeIf { it.isNotEmpty() }
                        ?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
                    photo.setImageBitmap(bitmap)
                    photo.visibility = if (bitmap != null) View.VISIBLE else View.INVISIBLE
                }
                val kept = java.io.File(filesDir, "avatar_$uid")
                show(runCatching { kept.readText() }.getOrNull())
                if (!kept.exists() && uid.isNotEmpty()) {
                    Bg.run({ Cloud.avatar(uid) }) { found ->
                        val encoded = found.getOrNull()
                        if (!isDestroyed && encoded != null) {
                            runCatching { kept.writeText(encoded) }
                            show(encoded)
                        }
                    }
                }
                val name = label(Cloud.name(this), 18f)
                name.gravity = android.view.Gravity.CENTER
                card.addView(name, matchWidth(8))
                card.addView(label(getString(R.string.profile_settings), 13f, getColor(R.color.hint_text)), matchWidth(20))
                fun row(text: CharSequence, dim: Boolean, onClick: (() -> Unit)?) {
                    val view = label(text, 16f, if (dim) getColor(R.color.hint_text) else null)
                    view.setPadding(0, dp(13), 0, dp(13))
                    if (onClick != null) view.setOnClickListener { onClick() }
                    card.addView(view, matchWidth(0))
                    val line = View(this)
                    line.setBackgroundColor(getColor(R.color.outline))
                    card.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
                }
                row("\uD83D\uDC64  " + Cloud.name(this), true, null)
                row("\u2709  $email", true, null)
                row(getString(R.string.profile_password), false) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.profile_password)
                        .setMessage(getString(R.string.profile_password_help, email))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.ok) { _, _ ->
                            call(R.string.profile_password_sent) { Cloud.resetPassword(appContext) }
                        }
                        .show()
                }
                val followed = app.flexdroid.data.Follows.all(this)
                row(getString(R.string.follow_list, followed.size), false) {
                    if (followed.isEmpty()) {
                        Toast.makeText(this, R.string.follow_none, Toast.LENGTH_LONG).show()
                    } else {
                        val ids = followed.keys.toList()
                        MaterialAlertDialogBuilder(this)
                            .setTitle(getString(R.string.follow_list, ids.size))
                            .setItems(ids.map { followed[it].orEmpty().ifBlank { "?" } }.toTypedArray()) { _, which ->
                                ProfileActivity.open(this, ids[which], followed[ids[which]].orEmpty())
                            }
                            .show()
                    }
                }
                row(getString(R.string.account_submitted), false) {
                    cloud.showMine()
                    glassTabs.selectedIndex = 1
                }
                card.addView(state, matchWidth(6))
            }
            val out = MaterialButton(this, null, android.R.attr.borderlessButtonStyle)
            out.setText(R.string.account_sign_out)
            out.setOnClickListener {
                Cloud.signOut(this)
                buildAccount(card)
            }
            card.addView(out, matchWidth(8))
            return
        }

        fun input(hintRes: Int, type: Int) = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_field)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setSingleLine()
            setHint(hintRes)
            inputType = type
        }
        val emailInput = input(
            R.string.account_email,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        )
        val passwordInput = input(
            R.string.account_password,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        val status = label("", 13f, getColor(R.color.hint_text))
        status.setText(R.string.account_out_help)

        /** Runs one account call and reports how it went under the fields. */
        fun attempt(doneText: Int?, work: (String, String) -> Unit) {
            val address = emailInput.text.toString().trim()
            val password = passwordInput.text.toString()
            status.setText(R.string.cloud_loading)
            Bg.run({ work(address, password) }) { result ->
                if (isDestroyed) return@run
                when {
                    result.isFailure -> status.text = CloudText.of(this, result.exceptionOrNull())
                    doneText != null -> status.setText(doneText)
                    else -> buildAccount(card)
                }
            }
        }

        val appContext = applicationContext
        card.addView(label(getString(R.string.account_title), 16f), matchWidth(0))
        card.addView(emailInput, matchWidth(8))
        card.addView(passwordInput, matchWidth(8))
        card.addView(status, matchWidth(6))

        val signIn = MaterialButton(this)
        signIn.setText(R.string.account_sign_in)
        signIn.setOnClickListener { attempt(null) { address, password -> Cloud.signIn(appContext, address, password) } }
        card.addView(signIn, matchWidth(8))

        val create = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        create.setText(R.string.account_create)
        create.setOnClickListener {
            attempt(null) { address, password -> Cloud.createAccount(appContext, address, password) }
        }
        card.addView(create, matchWidth(4))

        val reset = MaterialButton(this, null, android.R.attr.borderlessButtonStyle)
        reset.setText(R.string.account_reset)
        reset.setOnClickListener { attempt(R.string.account_reset_sent) { address, _ -> Cloud.resetPassword(address) } }
        card.addView(reset, matchWidth(0))
    }

    /** Opens the file picker; any file is offered because few apps label .json files properly. */
    private fun importPatch() = openImport.launch(arrayOf("*/*"))

    /**
     * Looks at the published releases. [silent] is the check made when the app opens:
     * it only speaks when there is something new.
     */
    private fun checkUpdate(silent: Boolean) {
        if (!silent) Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show()
        Bg.run({ Updater.latest() }) { result ->
            if (isDestroyed) return@run
            if (result.isSuccess) Prefs.setLastUpdateCheck(this, System.currentTimeMillis())
            val release = result.getOrNull()
            when {
                release != null && Updater.isNewer(release.version, BuildConfig.VERSION_NAME) -> offerUpdate(release)
                silent -> Unit
                result.isFailure -> Toast.makeText(this, R.string.update_failed, Toast.LENGTH_LONG).show()
                else -> Toast.makeText(this, R.string.update_none, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** What changed in each version, as Flex lists under Updates. */
    private fun showHistory() {
        Toast.makeText(this, R.string.cloud_loading, Toast.LENGTH_SHORT).show()
        Bg.run({ Updater.history() }) { result ->
            if (isDestroyed) return@run
            val versions = result.getOrNull()
            if (versions == null) {
                Toast.makeText(this, R.string.update_failed, Toast.LENGTH_LONG).show()
                return@run
            }
            val text = android.text.SpannableStringBuilder()
            for (past in versions) {
                val start = text.length
                text.append(past.version).append("  ·  ").append(
                    if (past.time > 0) java.text.DateFormat.getDateInstance().format(java.util.Date(past.time)) else past.date
                ).append("\n")
                text.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, text.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                text.setSpan(
                    android.text.style.ForegroundColorSpan(getColor(R.color.accent)), start, start + past.version.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                text.append(past.notes.replace("**", "")).append("\n\n")
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.update_history)
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun offerUpdate(release: Updater.Release) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_title, release.version))
            .setMessage(release.notes.ifEmpty { getString(R.string.update_message) })
            .setNegativeButton(R.string.update_later, null)
            .setNeutralButton(R.string.update_open_page) { _, _ -> openPage(release) }
            .setPositiveButton(R.string.update_now) { _, _ -> installUpdate(release) }
            .show()
    }

    private fun openPage(release: Updater.Release) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(release.pageUrl))) }
    }

    /** Downloads the APK and installs it with root; without root the release page is opened instead. */
    private fun installUpdate(release: Updater.Release) {
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_title, release.version))
            .setMessage(getString(R.string.update_downloading, 0))
            .setCancelable(false)
            .show()
        val appContext = applicationContext
        // Counted for the list under Dash > Updates; it does not matter if this fails.
        Bg.run({ runCatching { Cloud.countUpdate(appContext, release.version.substringBefore(' ')) } }) { }
        Bg.run({
            val file = Updater.download(appContext, release) { percent ->
                runOnUiThread { if (progress.isShowing) progress.setMessage(getString(R.string.update_downloading, percent)) }
            }
            runOnUiThread { if (progress.isShowing) progress.setMessage(getString(R.string.update_installing)) }
            Updater.install(file)
        }) { result ->
            if (isDestroyed) return@run
            progress.dismiss()
            // A working install closes the app before this runs, so being here means it failed.
            val (ok, output) = result.getOrDefault(Pair(false, result.exceptionOrNull()?.message.orEmpty()))
            if (!ok || !output.contains("Success")) {
                Toast.makeText(this, R.string.update_install_failed, Toast.LENGTH_LONG).show()
                openPage(release)
            }
        }
    }

    private fun openPatch(id: String) {
        startActivity(Intent(this, PatchActivity::class.java).putExtra(Extras.PATCH_ID, id))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun matchWidth(topMarginDp: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(topMarginDp) }

    private companion object {
        const val STATE_TAB = "tab"
        const val STATE_DASH = "dash"
        const val MAX_IMPORT_BYTES = 4 * 1024 * 1024
    }
}
