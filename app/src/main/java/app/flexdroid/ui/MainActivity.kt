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
        // Keep only the TabBar API that is certain to compile in v2.0.11:
        // onTabSelected and selectedIndex. Backdrop properties are left at library defaults.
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

    /** A wrong patch in the system can stop the device from s
