package com.airplay.tv.app.settings

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.airplay.tv.app.AirPlayService
import com.airplay.tv.app.R
import com.airplay.tv.core.ReceiverStatus
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.settings.ReceiverPreferences

/**
 * Advanced settings screen for Android TV.
 *
 * Layout: a left rail with the seven sections and a detail panel on the right. Everything is
 * reachable with the remote: UP/DOWN moves inside the rail (the section preview follows the
 * focus), RIGHT enters the detail panel, LEFT returns to the rail and BACK goes up one level.
 * All edits are applied and persisted immediately through [ImageSettingsStore] and
 * [ReceiverPreferences]; the home screen applies the image configuration to the live renderer
 * in real time.
 */
class SettingsActivity : Activity() {

    enum class Section(val title: String, val caption: String) {
        IMAGE("Imagen", "Escalado · zoom · orientación"),
        VIDEO("Vídeo", "Latencia · formato · fluidez"),
        AUDIO("Audio", "Volumen · buffer · boost"),
        NETWORK("Red", "IP · Bonjour · nombre"),
        PERFORMANCE("Rendimiento", "Latencia · fluidez · FPS"),
        DIAGNOSTICS("Diagnóstico", "Logs · dispositivo"),
        SYSTEM("Sistema", "Versión · reiniciar · salir"),
    }

    private class SectionContent(
        val view: View,
        val firstFocusable: View?,
        val refresh: () -> Unit,
    )

    internal lateinit var ui: SettingsUi
        private set
    internal lateinit var prefs: ReceiverPreferences
        private set

    private lateinit var navContainer: LinearLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var liveBadge: TextView

    private val navItems = LinkedHashMap<Section, View>()
    private val sections = HashMap<Section, SectionContent>()
    private var selected = Section.IMAGE

    private var service: AirPlayService? = null
    private var bound = false
    /** True from bindService() until unbindService(); symmetric unbind (V-19). */
    private var bindRequested = false

    private val handler = Handler(Looper.getMainLooper())

    private val liveTick = object : Runnable {
        override fun run() {
            refreshLive()
            handler.postDelayed(this, 1_000L)
        }
    }

    private val statusListener: (ReceiverStatus.State) -> Unit = { handler.post { updateLiveBadge() } }

    private val imageListener: (ImageConfig) -> Unit = {
        handler.post { sections[selected]?.refresh?.invoke() }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? AirPlayService.LocalBinder)?.service()
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_settings)

        ImageSettingsStore.initialize(applicationContext)
        FramePacingStore.initialize(applicationContext)
        prefs = ReceiverPreferences(this)
        ui = SettingsUi(this)

        navContainer = findViewById(R.id.settings_nav)
        contentContainer = findViewById(R.id.settings_content)
        liveBadge = findViewById(R.id.settings_live_badge)

        buildNavigation()

        val requested = runCatching {
            Section.valueOf(intent.getStringExtra(EXTRA_SECTION).orEmpty())
        }.getOrDefault(Section.IMAGE)
        selected = requested
        showSection(selected, moveFocus = false)
        updateLiveBadge()
        handler.post {
            if (!isFinishing) navItems[selected]?.requestFocus()
        }
    }

    override fun onStart() {
        super.onStart()
        ReceiverStatus.addListener(statusListener)
        ImageSettingsStore.addListener(imageListener)
        bindRequested = true
        bindService(Intent(this, AirPlayService::class.java), connection, Context.BIND_AUTO_CREATE)
        updateLiveBadge()
        handler.post(liveTick)
    }

    override fun onStop() {
        handler.removeCallbacks(liveTick)
        ReceiverStatus.removeListener(statusListener)
        ImageSettingsStore.removeListener(imageListener)
        if (bindRequested) {
            bindRequested = false
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val focus = currentFocus
        if (focus != null && isInsideContent(focus)) {
            navItems[selected]?.requestFocus()
            return
        }
        super.onBackPressed()
    }

    // ---------------------------------------------------------------------- navigation

    private fun buildNavigation() {
        for (section in Section.entries) {
            val item = layoutInflater.inflate(R.layout.item_settings_nav, navContainer, false)
            item.id = View.generateViewId()
            item.findViewById<TextView>(R.id.nav_item_title).text = section.title
            item.findViewById<TextView>(R.id.nav_item_caption).text = section.caption
            item.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus && selected != section) {
                    selected = section
                    updateNavVisuals()
                    showSection(section, moveFocus = false)
                }
                updateNavVisuals()
            }
            item.setOnClickListener { focusContent() }
            item.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    focusContent()
                    true
                } else {
                    false
                }
            }
            navContainer.addView(item)
            navItems[section] = item
        }
        updateNavVisuals()
    }

    private fun updateNavVisuals() {
        for ((section, item) in navItems) {
            val isSelected = section == selected
            val isFocused = item.hasFocus()
            item.isSelected = isSelected
            item.findViewById<View>(R.id.nav_item_accent).visibility =
                if (isSelected || isFocused) View.VISIBLE else View.INVISIBLE
            item.findViewById<View>(R.id.nav_item_chevron).visibility =
                if (isSelected || isFocused) View.VISIBLE else View.INVISIBLE
            val title = item.findViewById<TextView>(R.id.nav_item_title)
            title.setTextColor(
                getColor(if (isSelected || isFocused) R.color.accent else R.color.text_primary),
            )
            item.findViewById<TextView>(R.id.nav_item_caption)
                .setTextColor(getColor(if (isFocused) R.color.text_secondary else R.color.settings_text_dim))
        }
    }

    private fun focusContent() {
        val first = sections[selected]?.firstFocusable
        if (first != null) {
            first.requestFocus()
        } else {
            navItems[selected]?.requestFocus()
        }
    }

    private fun isInsideContent(view: View): Boolean {
        var parent: ViewGroup? = view.parent as? ViewGroup
        while (parent != null) {
            if (parent === contentContainer) return true
            parent = parent.parent as? ViewGroup
        }
        return false
    }

    // ------------------------------------------------------------------------ sections

    private fun showSection(section: Section, moveFocus: Boolean) {
        selected = section
        val content = sections[section] ?: buildSection(section).also { sections[section] = it }
        updateNavVisuals()
        if (content.view.parent === contentContainer) {
            content.refresh()
            wireFocus()
            if (moveFocus) content.firstFocusable?.requestFocus()
            return
        }
        contentContainer.removeAllViews()
        contentContainer.addView(
            content.view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        updateNavVisuals()
        wireFocus()
        content.refresh()
        if (moveFocus) content.firstFocusable?.requestFocus()
    }

    private fun buildSection(section: Section): SectionContent {
        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.clipToPadding = false
        scroll.scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(ui.dp(18), ui.dp(14), ui.dp(18), ui.dp(22))
        scroll.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        ui.beginSection()
        val refresh = when (section) {
            Section.IMAGE -> ImageSection.build(this, ui, root)
            Section.VIDEO -> VideoSection.build(this, ui, root)
            Section.AUDIO -> AudioSection.build(this, ui, root)
            Section.NETWORK -> NetworkSection.build(this, ui, root)
            Section.PERFORMANCE -> PerformanceSection.build(this, ui, root)
            Section.DIAGNOSTICS -> DiagnosticsSection.build(this, ui, root)
            Section.SYSTEM -> SystemSection.build(this, ui, root)
        }
        return SectionContent(scroll, ui.firstFocusable, refresh)
    }

    private fun wireFocus() {
        val first = sections[selected]?.firstFocusable ?: return
        val nav = navItems[selected] ?: return
        for (item in navItems.values) item.nextFocusRightId = first.id
        first.nextFocusLeftId = nav.id
    }

    private fun refreshLive() {
        StreamStatsStore.refresh()
        updateLiveBadge()
        sections[selected]?.refresh?.invoke()
    }

    private fun updateLiveBadge() {
        val status = ReceiverStatus.current
        val (text, colorRes) = when {
            status.session.mirroring -> "Sesión activa · ${status.session.clientAddress ?: "cliente AirPlay"}" to R.color.success
            status.session.connected -> "Sesión conectada" to R.color.success
            status.advertising && status.serverRunning -> "Disponible como destino AirPlay" to R.color.accent
            !status.serviceRunning -> "Receptor detenido" to R.color.warning
            status.lastError != null -> "Error: ${status.lastError}" to R.color.error
            else -> "Iniciando receptor…" to R.color.warning
        }
        liveBadge.text = text
        liveBadge.setTextColor(getColor(colorRes))
    }

    // ------------------------------------------------------------------------ actions

    internal fun applyImageToPlayback() {
        ImageSettingsStore.set(ImageSettingsStore.current)
        ui.toast("Configuración de imagen aplicada a la reproducción")
    }

    /** Moves the focus to the nav rail of [section] (used by cross-section shortcuts). */
    internal fun jumpToSection(section: Section) {
        navItems[section]?.requestFocus()
    }

    internal fun restartReceiver() {
        AirPlayService.start(this)
        val current = service
        if (current != null) {
            current.restartReceiver()
            ui.toast("Reiniciando el receptor AirPlay…")
        } else {
            ui.toast("Iniciando el receptor AirPlay…")
        }
    }

    internal fun appVersionName(): String = runCatching {
        val info = packageManager.getPackageInfo(packageName, 0)
        @Suppress("DEPRECATION")
        val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        "${info.versionName} (build $code)"
    }.getOrDefault("—")

    companion object {
        private const val EXTRA_SECTION = "com.airplay.tv.app.settings.extra.SECTION"

        fun start(context: Context, section: Section? = null) {
            val intent = Intent(context, SettingsActivity::class.java)
            if (section != null) intent.putExtra(EXTRA_SECTION, section.name)
            context.startActivity(intent)
        }
    }
}
