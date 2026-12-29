package io.github.kichikuou.xsystem4

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Html
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import io.github.kichikuou.xsystem4.sync.AndroidKeystoreCipher
import io.github.kichikuou.xsystem4.sync.DriveAuthManager
import io.github.kichikuou.xsystem4.sync.SaveSyncCoordinator
import io.github.kichikuou.xsystem4.sync.SaveSyncRules
import io.github.kichikuou.xsystem4.sync.SyncBadge
import io.github.kichikuou.xsystem4.sync.SyncPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val ICON_SIZE_DP = 40
private const val INSTALL_REQUEST = 1
private const val IMPORT_OAUTH_JSON_REQUEST = 2

private class GameListAdapter(
    activity: Activity,
    private val gameList: GameList,
    private val syncPrefs: SyncPreferencesStore
) : BaseAdapter() {
    companion object {
        private var defaultTextColor: ColorStateList? = null
    }
    private val context: Context = activity

    override fun getCount(): Int = gameList.size
    override fun getItem(position: Int): Any = gameList[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val item = gameList[position]
        val view = convertView
            ?: LayoutInflater.from(context).inflate(R.layout.launcher_item, parent, false)
        val icon = item.getIconBitmap((ICON_SIZE_DP * context.resources.displayMetrics.density).toInt())
        view.findViewById<ImageView>(R.id.icon).setImageBitmap(icon)
        val title = view.findViewById<TextView>(R.id.title)
        if (defaultTextColor == null)
            defaultTextColor = title.textColors
        title.text = item.name
        if (item.error != null)
            title.setTextColor(Color.GRAY)
        else
            title.setTextColor(defaultTextColor)

        val syncView = view.findViewById<TextView>(R.id.sync_status)
        if (item.error != null || item.savedir == null) {
            syncView.visibility = View.GONE
        } else {
            val gameKey = try {
                SaveSyncRules.sanitizeGameKey(item.name)
            } catch (_: IllegalArgumentException) {
                null
            }
            if (gameKey == null) {
                syncView.visibility = View.GONE
            } else {
                val status = syncPrefs.getGameStatus(gameKey)
                val (label, color) = when (status.badge) {
                    SyncBadge.SYNCED -> "☁️ Synced" to Color.rgb(76, 175, 80)
                    SyncBadge.PENDING -> "☁️ Pending" to Color.rgb(255, 193, 7)
                    SyncBadge.OFFLINE -> "☁️ Offline" to Color.GRAY
                    SyncBadge.CONFLICT_BACKED_UP -> "⚠️ Conflict backed up" to Color.rgb(255, 152, 0)
                    SyncBadge.ERROR -> "⚠️ Sync error" to Color.rgb(244, 67, 54)
                    SyncBadge.NOT_CONNECTED -> "☁️ Drive not connected" to Color.GRAY
                }
                val text = if (status.summary.isNotBlank() && status.badge != SyncBadge.NOT_CONNECTED) {
                    "$label · ${status.summary}"
                } else {
                    label
                }
                syncView.text = text
                syncView.setTextColor(color)
                syncView.visibility = View.VISIBLE
            }
        }
        return view
    }
}

class LauncherActivity : Activity(), GameListObserver {
    companion object {
        private var savedGameList: GameList? = null
    }

    private lateinit var gameList: GameList
    private lateinit var adapter: GameListAdapter
    private lateinit var syncPrefs: SyncPreferencesStore
    private lateinit var driveAuth: DriveAuthManager
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var progressDialog: Dialog? = null
    private var launchingGame = false

    private val syncStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SaveSyncCoordinator.ACTION_SYNC_STATUS_CHANGED) {
                adapter.notifyDataSetChanged()
                val conflicts = intent.getIntExtra(SaveSyncCoordinator.EXTRA_CONFLICT_COUNT, 0)
                if (conflicts > 0) {
                    Toast.makeText(
                        this@LauncherActivity,
                        "⚠️ Save conflict resolved — older copy saved to .backups/",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.launcher)

        syncPrefs = SyncPreferencesStore(this)
        driveAuth = DriveAuthManager(syncPrefs)

        gameList = getGameList(refresh = false)
        gameList.observer = this
        adapter = GameListAdapter(this, gameList, syncPrefs)

        val listView = findViewById<ListView>(R.id.list)
        listView.adapter = adapter
        listView.emptyView = findViewById(R.id.empty)
        findViewById<TextView>(R.id.usage).text = Html.fromHtml(getString(R.string.usage))
        listView.setOnItemClickListener { _, _, pos, _ ->
            onListItemClick(listView.adapter.getItem(pos) as Item)
        }
        listView.setOnItemLongClickListener { _, _, pos, _ ->
            onItemLongClick(listView.adapter.getItem(pos) as Item)
        }
        renderInstallState(gameList.installState)
        registerSyncStatusReceiver()
    }

    override fun onResume() {
        super.onResume()
        launchingGame = false
        adapter.notifyDataSetChanged()
    }

    override fun onDestroy() {
        unregisterSyncStatusReceiver()
        uiScope.cancel()
        if (gameList.observer === this) {
            gameList.observer = null
        }
        dismissProgressDialog()
        super.onDestroy()
    }

    private fun registerSyncStatusReceiver() {
        val filter = IntentFilter(SaveSyncCoordinator.ACTION_SYNC_STATUS_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(syncStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(syncStatusReceiver, filter)
        }
    }

    private fun unregisterSyncStatusReceiver() {
        try {
            unregisterReceiver(syncStatusReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.launcher_menu, menu)
        // The charset parameter of ZipInputStream is not supported on Android <7.0.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            menu.findItem(R.id.install_from_zip).isEnabled = false
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.drive_sync_settings -> {
                showDriveSyncDialog()
                true
            }
            R.id.sync_now -> {
                triggerSyncAllGames("manual_menu")
                true
            }
            R.id.refresh -> {
                setGameList(getGameList(refresh = true))
                true
            }
            R.id.install_from_zip -> {
                val i = Intent(Intent.ACTION_GET_CONTENT)
                i.type = "application/zip"
                startActivityForResult(Intent.createChooser(i, getString(R.string.choose_a_file)), INSTALL_REQUEST)
                true
            }
            R.id.help -> {
                AlertDialog.Builder(this)
                    .setMessage(Html.fromHtml(getString(R.string.usage)))
                    .show()
                true
            }
            R.id.licenses -> {
                val intent = Intent(this, LicensesMenuActivity::class.java)
                startActivity(intent)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK)
            return
        val uri = data?.data ?: return
        when (requestCode) {
            INSTALL_REQUEST -> {
                val input = contentResolver.openInputStream(uri) ?: return
                gameList.install(input)
                renderInstallState(gameList.installState)
            }
            IMPORT_OAUTH_JSON_REQUEST -> {
                importOAuthClientJson(uri)
            }
        }
    }

    private fun importOAuthClientJson(uri: Uri) {
        if (!AndroidKeystoreCipher.isSupported()) {
            Toast.makeText(
                this,
                "Google Drive sync requires Android 6.0 (API 23) or higher",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val raw = try {
            contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (e: Exception) {
            null
        }
        if (raw.isNullOrBlank() || !driveAuth.importClientConfigJson(raw)) {
            Toast.makeText(
                this,
                "Invalid Google OAuth JSON (expected client_secret_*.json)",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        Toast.makeText(
            this,
            "OAuth client imported (encrypted in Android Keystore). Tap Sign in with Google.",
            Toast.LENGTH_LONG
        ).show()
        showDriveSyncDialog()
    }

    private fun showDriveSyncDialog() {
        if (!AndroidKeystoreCipher.isSupported()) {
            Toast.makeText(
                this,
                "Google Drive sync requires Android 6.0 (API 23) or higher",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val configured = driveAuth.isConfigured()
        val signedIn = driveAuth.isSignedIn()
        val options = mutableListOf<String>()
        options.add(
            if (configured) "Import OAuth Client JSON (imported ✓)"
            else "Import OAuth Client JSON (client_secret_*.json)"
        )
        if (configured && !signedIn) {
            options.add("Sign in with Google Drive")
        }
        if (signedIn) {
            options.add("Sync All Games Now")
            options.add("Sign Out of Google Drive")
        }
        options.add("Excluded Files (Settings)")
        val title = if (signedIn) "Google Drive Sync (Connected)" else "Google Drive Sync"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    options[0] -> {
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))
                        }
                        startActivityForResult(intent, IMPORT_OAUTH_JSON_REQUEST)
                    }
                    "Sign in with Google Drive" -> startInteractiveDriveSignIn()
                    "Sync All Games Now" -> triggerSyncAllGames("dialog_manual")
                    "Sign Out of Google Drive" -> {
                        driveAuth.signOut(this)
                        adapter.notifyDataSetChanged()
                        Toast.makeText(this, "Signed out of Google Drive", Toast.LENGTH_SHORT).show()
                    }
                    "Excluded Files (Settings)" -> showExcludedFilesDialog()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showExcludedFilesDialog() {
        val input = EditText(this).apply {
            hint = "e.g. Custom*.sav, Debug.json"
            setText(syncPrefs.getExtraExcludes().sorted().joinToString(", "))
        }
        AlertDialog.Builder(this)
            .setTitle("Excluded Save Files")
            .setMessage(
                "Always excluded: Volume.sav, DrawSetting.cof, Config.asd, *.tmp.\n" +
                    "Extra exclusions (comma-separated globs):"
            )
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val patterns = input.text.toString()
                    .split(',', '\n', ';')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                syncPrefs.setExtraExcludes(patterns)
                Toast.makeText(this, "Saved ${patterns.size} extra exclusion(s)", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startInteractiveDriveSignIn() {
        Toast.makeText(this, "Opening browser for Google Drive sign-in…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            val result = driveAuth.signInInteractive(
                openBrowser = { url ->
                    val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    startActivity(browserIntent)
                }
            )
            if (isFinishing || isDestroyed) return@launch
            result.fold(
                onSuccess = {
                    adapter.notifyDataSetChanged()
                    Toast.makeText(
                        this@LauncherActivity,
                        "Google Drive Sync connected!",
                        Toast.LENGTH_LONG
                    ).show()
                    triggerSyncAllGames("initial_sign_in")
                },
                onFailure = { err ->
                    AlertDialog.Builder(this@LauncherActivity)
                        .setTitle("Drive Sign-in Failed")
                        .setMessage(err.message ?: err.javaClass.simpleName)
                        .setPositiveButton(R.string.ok, null)
                        .show()
                }
            )
        }
    }

    private fun triggerSyncAllGames(reason: String) {
        if (!driveAuth.isSignedIn()) {
            showDriveSyncDialog()
            return
        }
        var queued = 0
        for (idx in 0 until gameList.size) {
            val item = gameList[idx]
            val saveDir = item.savedir
            if (item.error == null && saveDir != null) {
                SaveSyncCoordinator.enqueueSyncInMainProcess(this, item.name, saveDir.path, reason)
                queued++
            }
        }
        adapter.notifyDataSetChanged()
        Toast.makeText(
            this,
            if (queued > 0) "Queued Google Drive sync for $queued game(s)" else "No installed games to sync",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onInstallProgress(path: String) {
        renderInstallState(gameList.installState)
    }

    override fun onInstallSuccess() {
        renderInstallState(gameList.installState)
    }

    override fun onInstallFailure(msgId: Int) {
        renderInstallState(gameList.installState)
    }

    private fun getGameList(refresh: Boolean): GameList {
        if (savedGameList == null || refresh && savedGameList?.installState is InstallState.Idle) {
            savedGameList = GameList(this)
        }
        return savedGameList!!
    }

    private fun setGameList(newGameList: GameList) {
        if (gameList.observer === this) {
            gameList.observer = null
        }
        gameList = newGameList
        gameList.observer = this
        adapter = GameListAdapter(this, gameList, syncPrefs)
        findViewById<ListView>(R.id.list).adapter = adapter
        renderInstallState(gameList.installState)
    }

    private fun onListItemClick(item: Item) {
        if (item.error != null) {
            AlertDialog.Builder(this)
                .setTitle(R.string.error)
                .setMessage(item.error)
                .setPositiveButton("OK", null)
                .show()
            return
        }
        if (launchingGame) return
        launchingGame = true

        val saveDir = item.savedir
        if (driveAuth.isSignedIn() && saveDir != null) {
            Toast.makeText(this, "Checking Google Drive saves…", Toast.LENGTH_SHORT).show()
            uiScope.launch {
                try {
                    SaveSyncCoordinator.runBoundedPreLaunchPull(
                        context = this@LauncherActivity,
                        gameName = item.name,
                        saveDir = saveDir,
                        timeoutMs = 4000L
                    )
                } finally {
                    if (!isFinishing && !isDestroyed) {
                        adapter.notifyDataSetChanged()
                        launchGameActivity(item)
                    } else {
                        launchingGame = false
                    }
                }
            }
        } else {
            launchGameActivity(item)
        }
    }

    private fun launchGameActivity(item: Item) {
        val i = Intent()
        i.setClass(applicationContext, XSystem4Activity::class.java)
        i.putExtra(XSystem4Activity.EXTRA_GAME_ROOT, item.path.path)
        i.putExtra(XSystem4Activity.EXTRA_SAVE_DIR, item.savedir!!.path)
        i.putExtra(XSystem4Activity.EXTRA_ENCODING, item.encoding)
        i.putExtra(XSystem4Activity.EXTRA_GAME_NAME, item.name)
        i.putExtra(XSystem4Activity.EXTRA_DRIVE_SYNC_SIGNED_IN, driveAuth.isSignedIn())
        i.putExtra(XSystem4Activity.EXTRA_VIEW_WIDTH, item.viewWidth)
        i.putExtra(XSystem4Activity.EXTRA_VIEW_HEIGHT, item.viewHeight)
        startActivity(i)
    }

    private fun onItemLongClick(item: Item): Boolean {
        AlertDialog.Builder(this).setTitle(R.string.uninstall_dialog_title)
            .setMessage(getString(R.string.uninstall_dialog_message, item.name))
            .setPositiveButton(R.string.ok) { _, _ ->
                gameList.uninstall(item)
                adapter.notifyDataSetChanged()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> }
            .show()
        return true
    }

    private fun renderInstallState(state: InstallState) {
        when (state) {
            InstallState.Idle -> dismissProgressDialog()
            is InstallState.Installing -> showProgressDialog(state.progress)
            InstallState.Succeeded -> {
                dismissProgressDialog()
                adapter.notifyDataSetChanged()
                gameList.consumeInstallResult()
            }
            is InstallState.Failed -> {
                dismissProgressDialog()
                AlertDialog.Builder(this).setTitle(R.string.error)
                    .setMessage(state.msgId)
                    .setPositiveButton(R.string.ok) { _, _ -> }
                    .show()
                gameList.consumeInstallResult()
            }
        }
    }

    private fun showProgressDialog(progress: String? = null) {
        if (progressDialog == null) {
            progressDialog = Dialog(this)
            progressDialog!!.apply {
                setTitle(R.string.install_dialog_title)
                setCancelable(false)
                setContentView(R.layout.progress_dialog)
                show()
            }
        }
        progress?.let {
            progressDialog?.findViewById<TextView>(R.id.text)?.text = getString(R.string.install_progress, it)
        }
    }

    private fun dismissProgressDialog() {
        progressDialog?.dismiss()
        progressDialog = null
    }
}
