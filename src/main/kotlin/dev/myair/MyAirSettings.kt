package dev.myair

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import dev.myair.editor.SessionLook
import dev.myair.editor.SessionPaneHost
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import dev.myair.actions.PresetsEditor
import dev.myair.actions.ProfilesEditor
import dev.myair.http.generateApiToken
import dev.myair.remote.DEFAULT_REMOTE_PORT
import dev.myair.remote.RemoteAuth
import dev.myair.remote.RemoteService
import dev.myair.remote.detectLanAddresses
import dev.myair.remote.detectTailscaleDnsName
import dev.myair.store.ProfileStore
import dev.myair.service.ClaudeSessionsService
import dev.myair.sessioninput.AppearanceEditor
import dev.myair.sessioninput.SessionAppearance
import dev.myair.sessioninput.SessionAppearanceListener
import dev.myair.store.Preset
import dev.myair.store.PresetStore
import com.intellij.ui.JBColor
import org.jetbrains.ide.BuiltInServerManager
import java.awt.datatransfer.StringSelection
import javax.swing.JLabel
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.dsl.builder.toNonNullableProperty
import com.intellij.ui.dsl.builder.toNullableProperty

/** Settings of this IDE, shared by all its projects. */
@Service
@State(name = "MyAirSettings", storages = [Storage("myAir.xml")])
class MyAirSettings : SimplePersistentStateComponent<MyAirSettings.Options>(Options()) {
    class Options : BaseState() {
        /** Where new worktrees go; a relative path resolves against the root of the repository's main checkout. */
        var worktreesDir by string(".claude/worktrees")

        /** Offer `my_air_set_brief` to agents and show the briefs they write. */
        var briefs by property(true)

        /** Let agents name their session's folder and title in `my_air_set_brief`; only while [briefs] is on. */
        var fileSessions by property(true)

        /** Width of the terminal in session tabs, centered in a wider tab; 0 fills the tab. */
        var terminalColumns by property(0)

        /** What new and resumed sessions, and the managers of folders whose look nobody chose, open as. */
        var sessionLook by enum(SessionLook.VIEW)

        /** How session views look, as [SessionAppearance.stored] writes it; null for the defaults. */
        var sessionAppearance by string(null)

        /** A session tab that closes leaves its `claude` running until it is idle ([dev.myair.editor.SessionTerminals]). */
        var keepDetached by property(true)

        /** The tools Haiku may call to read a Jira issue when naming branches or starting from a Jira ticket, separated by spaces. */
        var jiraTools by string("mcp__atlassian__getJiraIssue mcp__atlassian__getAccessibleAtlassianResources")

        /** Natural-language or mapping rules Haiku uses to pick a base branch from a Jira ticket's Fix Versions. */
        var jiraBaseBranchRules by string("Fix version \"next-release\" -> release/highway")

        /** Expose `/api/my-air/...` on the IDE's built-in loopback HTTP server for browser extensions. */
        var httpApiEnabled by property(false)

        /** Shared secret required in `X-My-Air-Token` for `/api/my-air/...` requests. */
        var httpApiToken by string(null)

        /** Run the embedded Android Remote Control HTTP/SSE server. */
        var remoteEnabled by property(false)

        /** Bind Android Remote Control on `0.0.0.0` (LAN) when true, or `127.0.0.1` (for Tailscale Serve) when false. */
        var remoteBindLan by property(true)

        /** TCP port for the Android Remote Control server. */
        var remotePort by property(DEFAULT_REMOTE_PORT)

        /** Shared pairing token for Android Remote Control. */
        var remoteToken by string(null)

        /** Optional public HTTPS base URL (e.g. Tailscale Serve `https://host.tailnet.ts.net`) used for the pairing URL. */
        var remotePublicUrl by string(null)
    }

    @Volatile private var savedAppearance = Result.success(SessionAppearance())
    @Volatile private var triedAppearance: SessionAppearance? = null

    override fun loadState(state: Options) {
        super.loadState(state)
        savedAppearance = runCatching { SessionAppearance.parse(state.sessionAppearance) }
            .onFailure { thisLogger().error("Cannot read how session views look from ${state.sessionAppearance}", it) }
    }

    /** How session views look now: what is being tried in the settings, else what is saved, and the defaults while that cannot be read. */
    val appearance: SessionAppearance get() = triedAppearance ?: savedAppearance.getOrDefault(SessionAppearance())

    /** Why the saved look cannot be read; null when it can. */
    val appearanceProblem: String? get() = savedAppearance.exceptionOrNull()?.message

    /** Shows [looks] in every open session view from now on. On the EDT. */
    fun saveAppearance(looks: SessionAppearance) {
        state.sessionAppearance = looks.stored()
        savedAppearance = Result.success(looks)
        triedAppearance = null
        appearanceChanged()
    }

    /** Shows [looks] without saving them; null goes back to the saved ones. On the EDT. */
    fun tryAppearance(looks: SessionAppearance?) {
        if (looks == triedAppearance) return
        triedAppearance = looks
        appearanceChanged()
    }

    private fun appearanceChanged() = ApplicationManager.getApplication().messageBus.syncPublisher(SessionAppearanceListener.TOPIC).appearanceChanged()

    val jiraTools: List<String> get() = state.jiraTools.orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }

    val jiraBaseBranchRules: String get() = state.jiraBaseBranchRules.orEmpty()

    val worktreesDir: String get() = checkNotNull(state.worktreesDir) { "worktrees directory is not set" }

    val briefs: Boolean get() = state.briefs

    val fileSessions: Boolean get() = state.briefs && state.fileSessions

    val terminalColumns: Int get() = state.terminalColumns

    val sessionLook: SessionLook get() = state.sessionLook

    val keepDetached: Boolean get() = state.keepDetached

    val httpApiEnabled: Boolean get() = state.httpApiEnabled

    val httpApiToken: String? get() = state.httpApiToken?.takeIf { it.isNotBlank() }

    val remoteEnabled: Boolean get() = state.remoteEnabled

    val remoteBindLan: Boolean get() = state.remoteBindLan

    val remotePort: Int get() = state.remotePort.coerceIn(1024, 65535)

    val remoteToken: String? get() = state.remoteToken?.takeIf { it.isNotBlank() }

    val remotePublicUrl: String? get() = state.remotePublicUrl?.trim()?.takeIf { it.isNotEmpty() }

    /** Ensures a non-blank token exists in state and returns it. */
    fun ensureHttpApiToken(): String = httpApiToken ?: generateApiToken().also { state.httpApiToken = it }

    /** Ensures a non-blank remote pairing token exists in state and returns it. */
    fun ensureRemoteToken(): String = remoteToken ?: generateApiToken().also { state.remoteToken = it }

    companion object {
        fun getInstance(): MyAirSettings = service()
    }
}

/** Settings › Tools › My Air. */
class MyAirConfigurable : BoundConfigurable("My Air") {
    override fun disposeUIResources() {
        super.disposeUIResources()
        // Cancelled: what was tried goes.
        MyAirSettings.getInstance().tryAppearance(null)
    }

    override fun createPanel() = panel {
        row("Worktrees directory:") {
            textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Worktrees Directory"))
                .bindText(MyAirSettings.getInstance().state::worktreesDir.toNonNullableProperty(""))
                .columns(COLUMNS_LARGE)
                .validationOnApply { if (it.text.isBlank()) error("Enter a directory") else null }
                .comment("New Claude Session in Worktree creates &lt;directory&gt;/&lt;id&gt;. A relative path resolves against the root of the repository's main checkout.")
        }
        lateinit var briefs: Cell<JBCheckBox>
        row {
            briefs = checkBox("Session briefs: let agents describe their goal and tasks (my_air_set_brief) and show them")
                .bindSelected(MyAirSettings.getInstance().state::briefs)
                .comment("Briefs show or hide at once. The IDE's MCP server lists its tools when the IDE starts, so the tool itself appears or goes away after a restart.")
        }
        row {
            checkBox("Agents file and title their sessions (folder and title in my_air_set_brief)")
                .bindSelected(MyAirSettings.getInstance().state::fileSessions)
                .enabledIf(briefs.selected)
                .comment("An agent may create a folder one level below an existing one; undo it in the folder history. Your own filing and /rename win. Sessions already placed stay when this is turned off.")
        }
        row("Open sessions in:") {
            comboBox(SessionLook.entries).bindItem(MyAirSettings.getInstance().state::sessionLook.toNullableProperty())
                .comment("For new and resumed sessions; a tab already open keeps what it shows, and its header switches it. The session view draws the conversation itself. The managers in plan, review, canvas and bot tabs follow this too, until you switch one in its header. A new profile's sign-in and a background job in such a tab show in the terminal.")
        }
        group("Session View") {
            val settings = MyAirSettings.getInstance()
            var touched = false
            var before = settings.appearance
            val editor = AppearanceEditor { touched = true; settings.tryAppearance(it) }
            row { cell(editor.component).comment("For every session view, shown in the open ones at once and kept with Apply.") }
            onReset {
                settings.tryAppearance(null)
                editor.show(settings.appearance, settings.appearanceProblem)
                touched = false
                before = editor.value
            }
            // A look that cannot be read is replaced only by a choice of the user's.
            onIsModified { touched && (settings.appearanceProblem != null || editor.value != before) }
            onApply {
                if (touched) settings.saveAppearance(editor.value)
                editor.show(settings.appearance, settings.appearanceProblem)
                touched = false
                before = editor.value
            }
        }
        row("Session tab width:") {
            spinner(0..1000).bindIntValue(MyAirSettings.getInstance().state::terminalColumns)
                .comment("Columns of the claude terminal, centered in a wider tab. 0 fills the tab.")
        }
        row {
            checkBox("Keep sessions running after their tab closes")
                .bindSelected(MyAirSettings.getInstance().state::keepDetached)
                .comment("claude goes on without the tab and ends once it has been idle for a minute with no background task of its own. Open the session again to see it. Close and Settle ends it at once.")
        }
        row("Jira MCP tools:") {
            textField().bindText(MyAirSettings.getInstance().state::jiraTools.toNonNullableProperty("")).columns(COLUMNS_LARGE)
                .comment("MCP tools Haiku may call to read a Jira issue (used by branch naming and Start from Jira Ticket), separated by spaces.")
        }
        row("Jira base branch rules:") {
            textArea()
                .bindText(MyAirSettings.getInstance().state::jiraBaseBranchRules.toNonNullableProperty(""))
                .rows(3)
                .columns(COLUMNS_LARGE)
                .comment("Hints for Haiku when choosing a base branch from a ticket's Fix Version (e.g. Fix version \"next-release\" -> release/highway).")
        }
        group("Local HTTP API") {
            lateinit var apiEnabled: Cell<JBCheckBox>
            lateinit var tokenField: JBTextField
            row {
                apiEnabled = checkBox("Enable local HTTP API on 127.0.0.1:${BuiltInServerManager.getInstance().port}/api/my-air/")
                    .bindSelected(MyAirSettings.getInstance().state::httpApiEnabled)
                    .comment("Lets browser extensions start sessions in a worktree. Requests must send the token below in the X-My-Air-Token header.")
            }
            row("API token:") {
                tokenField = textField()
                    .bindText(MyAirSettings.getInstance().state::httpApiToken.toNonNullableProperty(""))
                    .columns(COLUMNS_LARGE)
                    .enabledIf(apiEnabled.selected)
                    .applyToComponent { isEditable = false }
                    .component
                button("Copy") {
                    if (tokenField.text.isNotBlank()) {
                        CopyPasteManager.getInstance().setContents(StringSelection(tokenField.text))
                    }
                }.enabledIf(apiEnabled.selected)
                button("Regenerate") {
                    tokenField.text = generateApiToken()
                }.enabledIf(apiEnabled.selected)
            }
            apiEnabled.component.addActionListener {
                if (apiEnabled.component.isSelected && tokenField.text.isBlank()) {
                    tokenField.text = generateApiToken()
                }
            }
        }
        group("Android Remote Control") {
            lateinit var remoteEnabled: Cell<JBCheckBox>
            lateinit var bindLanCheck: Cell<JBCheckBox>
            lateinit var portSpinner: javax.swing.JSpinner
            lateinit var publicUrlField: JBTextField
            lateinit var remoteTokenField: JBTextField
            lateinit var pairingUrlField: JBTextField
            lateinit var statusLabel: JLabel
            val lanHost = detectLanAddresses().firstOrNull() ?: "127.0.0.1"

            fun updatePairingUrl() {
                val host = if (bindLanCheck.component.isSelected) lanHost else "127.0.0.1"
                val port = (portSpinner.value as? Int) ?: DEFAULT_REMOTE_PORT
                val tok = remoteTokenField.text.trim()
                val publicUrl = publicUrlField.text.trim()
                pairingUrlField.text = when {
                    tok.isEmpty() -> ""
                    publicUrl.isNotEmpty() -> RemoteAuth.pairingUrlFromBase(publicUrl, tok)
                    else -> RemoteAuth.pairingUrl(host, port, tok)
                }
            }

            row {
                remoteEnabled = checkBox("Enable Android Remote Control PWA server")
                    .bindSelected(MyAirSettings.getInstance().state::remoteEnabled)
                    .comment("Open the pairing URL on your Android phone or tablet (Chrome › Add to Home screen) to view, open, start, and reply to sessions.")
            }
            row {
                bindLanCheck = checkBox("Listen on local Wi-Fi (0.0.0.0) — uncheck for Tailscale Serve (127.0.0.1)")
                    .bindSelected(MyAirSettings.getInstance().state::remoteBindLan)
                    .enabledIf(remoteEnabled.selected)
            }
            row("Port:") {
                portSpinner = spinner(1024..65535)
                    .bindIntValue(MyAirSettings.getInstance().state::remotePort)
                    .enabledIf(remoteEnabled.selected)
                    .component
                statusLabel = label(RemoteService.getInstance().statusText()).component
            }
            row("Public HTTPS URL:") {
                publicUrlField = textField()
                    .bindText(MyAirSettings.getInstance().state::remotePublicUrl.toNonNullableProperty(""))
                    .columns(COLUMNS_LARGE)
                    .enabledIf(remoteEnabled.selected)
                    .comment("Optional Tailscale Serve / reverse-proxy URL (e.g. https://my-pc.tailnet.ts.net). When set, Pairing URL uses it.")
                    .component
                button("Detect Tailscale") {
                    statusLabel.text = "Detecting Tailscale…"
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val dns = detectTailscaleDnsName()
                        ApplicationManager.getApplication().invokeLater {
                            if (dns != null) {
                                publicUrlField.text = "https://$dns"
                                updatePairingUrl()
                                statusLabel.text = "Detected Tailscale: $dns"
                            } else {
                                statusLabel.text = "Tailscale not detected (is tailscale CLI running?)"
                            }
                        }
                    }
                }.enabledIf(remoteEnabled.selected)
                button("Copy tailscale serve") {
                    val port = (portSpinner.value as? Int) ?: DEFAULT_REMOTE_PORT
                    CopyPasteManager.getInstance().setContents(StringSelection("tailscale serve --bg http://127.0.0.1:$port"))
                    statusLabel.text = "Copied: tailscale serve --bg http://127.0.0.1:$port"
                }.enabledIf(remoteEnabled.selected)
            }
            row("Pairing URL:") {
                pairingUrlField = textField()
                    .columns(COLUMNS_LARGE)
                    .enabledIf(remoteEnabled.selected)
                    .applyToComponent { isEditable = false }
                    .component
                button("Copy URL") {
                    if (pairingUrlField.text.isNotBlank()) {
                        CopyPasteManager.getInstance().setContents(StringSelection(pairingUrlField.text))
                    }
                }.enabledIf(remoteEnabled.selected)
            }
            row("Remote token:") {
                remoteTokenField = textField()
                    .bindText(MyAirSettings.getInstance().state::remoteToken.toNonNullableProperty(""))
                    .columns(COLUMNS_LARGE)
                    .enabledIf(remoteEnabled.selected)
                    .applyToComponent { isEditable = false }
                    .component
                button("Copy") {
                    if (remoteTokenField.text.isNotBlank()) {
                        CopyPasteManager.getInstance().setContents(StringSelection(remoteTokenField.text))
                    }
                }.enabledIf(remoteEnabled.selected)
                button("Regenerate") {
                    remoteTokenField.text = generateApiToken()
                    updatePairingUrl()
                }.enabledIf(remoteEnabled.selected)
                button("Revoke Devices") {
                    RemoteService.getInstance().revokeAllDevices()
                }.enabledIf(remoteEnabled.selected)
            }
            remoteEnabled.component.addActionListener {
                if (remoteEnabled.component.isSelected && remoteTokenField.text.isBlank()) {
                    remoteTokenField.text = generateApiToken()
                }
                updatePairingUrl()
            }
            bindLanCheck.component.addActionListener { updatePairingUrl() }
            portSpinner.addChangeListener { updatePairingUrl() }
            publicUrlField.document.addDocumentListener(object : javax.swing.event.DocumentListener {
                override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = updatePairingUrl()
                override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = updatePairingUrl()
                override fun changedUpdate(e: javax.swing.event.DocumentEvent?) = updatePairingUrl()
            })
            onReset {
                updatePairingUrl()
                statusLabel.text = RemoteService.getInstance().statusText()
            }
            onApply {
                RemoteService.getInstance().reconfigure()
                updatePairingUrl()
                statusLabel.text = RemoteService.getInstance().statusText()
            }
        }
        val profiles = ProfilesEditor()
        group("Claude Profiles") {
            row {
                cell(profiles.component).align(Align.FILL)
                    .comment("Claude Code configuration directories (CLAUDE_CONFIG_DIR) with their own login, in ${ProfileStore.getInstance().file}. Add and Remove take effect at once; Remove keeps the directory.")
            }.resizableRow()
        }
        onReset { profiles.reload() }
        val presets = PresetsEditor()
        // What the file held at reset; null when it is broken, which leaves it to be fixed by hand.
        var saved: List<Preset>? = null
        lateinit var broken: JLabel
        group("Session Configurations") {
            row { broken = label("").applyToComponent { foreground = JBColor.RED }.component }
            row {
                cell(presets.component).align(Align.FILL)
                    .comment("Started from the toolbar of Claude Sessions. Kept in ${PresetStore.INSTANCE.file}, shared by every IDE.")
            }.resizableRow()
        }
        onReset {
            val read = PresetStore.INSTANCE.read()
            saved = read.getOrNull()
            presets.presets = saved.orEmpty()
            presets.component.isVisible = saved != null
            broken.text = read.exceptionOrNull()?.let { "Fix ${PresetStore.INSTANCE.file} by hand: ${it.message}" }.orEmpty()
        }
        onIsModified { saved != null && presets.presets != saved }
        onApply {
            if (saved != null) {
                PresetStore.INSTANCE.write(presets.presets)
                saved = presets.presets
            }
        }
        onApply { ClaudeSessionsService.getInstance().refresh() }
        onApply {
            ProjectManager.getInstance().openProjects.flatMap { FileEditorManager.getInstance(it).allEditors.asList() }
                .filterIsInstance<SessionPaneHost>().forEach { it.pane?.component?.revalidate() }
        }
    }
}
