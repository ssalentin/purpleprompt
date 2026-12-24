package dev.t3talk

import android.content.Context
import dev.t3talk.costs.CostTracker
import dev.t3talk.direct.DirectApi
import dev.t3talk.direct.EncryptedDirectStore
import dev.t3talk.direct.T3Login
import dev.t3talk.live.ActivatablePeer
import dev.t3talk.live.InstantConfig
import dev.t3talk.live.InstantConnectManager
import dev.t3talk.live.InstantExecutor
import dev.t3talk.live.InstantStatus
import dev.t3talk.live.KeyCheckResult
import dev.t3talk.live.OpenAiLiveClient
import dev.t3talk.live.PreparedCall
import dev.t3talk.live.asInstantSignalling
import dev.t3talk.security.DeviceCredentials
import dev.t3talk.security.BootstrapCache
import dev.t3talk.security.DeviceStore
import dev.t3talk.security.OpenAiKeyStore
import dev.t3talk.security.PairingData

/** Only preferences, encrypted credentials, cost ledger and encrypted project metadata survive process death. */
internal object Talk {
    private lateinit var store: DeviceStore
    internal lateinit var keyStore: OpenAiKeyStore
    private lateinit var prefs: android.content.SharedPreferences
    private var application: Context? = null
    internal var openAiClient = OpenAiLiveClient()
    var pendingSetupContinue = false
    lateinit var costs: CostTracker
        private set
    @Volatile private var cachedOpenAiKey: String? = null
    val hasOpenAiKey get() = !cachedOpenAiKey.isNullOrBlank()
    val openAiKeyMasked get() = cachedOpenAiKey?.let(OpenAiKeyStore::masked)
    val openAiKeyFingerprint get() = cachedOpenAiKey?.let(OpenAiKeyStore::fingerprint).orEmpty()
    var instantConnectEnabled = true
        private set
    val instantStatus: InstantStatus get() = instantManager?.status ?: InstantStatus.OFF
    private var instantManager: InstantConnectManager<RtcPeer>? = null
    private val instantTokens = mutableMapOf<Any, Runnable>()
    private var epoch = 0
    private var startTicket: Any? = null
    val starting get() = startTicket != null
    var blockedStart = false
    var loading = true
    var pairing = false
    private var login: T3Login? = null
    val awaitingBrowser get() = login != null
    var api: TalkApi? = null
    var catalog: Catalog? = null
    var call: LiveCall? = null
    var previous: ConversationJobs? = null
    val conversation get() = call?.jobs ?: previous
    var jobs: List<Job> = emptyList()
    var activeCount = 0
    var error: String? = null
    var target: Job? = null
    var projectId = ""
    var preferredProject: String? = null
        private set
    var autoRoute = false
        private set
    val configuredProject get() = preferredProject?.takeIf { id -> catalog?.projects?.any { it.id == id } == true }
        ?: catalog?.defaultProject.orEmpty()
    val startProject get() = if (autoRoute) "auto" else configuredProject
    // Keep an ongoing call's implicit destination stable, including in automatic mode.
    val autoDestination get() = catalog?.let { c ->
        configuredProject.takeUnless(c::isFree) ?: c.defaultProject.takeUnless(c::isFree)
            ?: c.projects.firstOrNull { !it.free }?.id ?: c.defaultProject
    }.orEmpty()
    val fallbackProject get() = call?.initialFallback ?: autoDestination
    var agent: Agent? = null
    var defaultEffort: String = DEFAULT_EFFORT_LOWEST
        internal set
    var voice = "default"
    private var phoneFallback = false
    val directConnection get() = api is DirectApi || catalog?.mode == "android"
    val androidVoice get() = (catalog?.mode == "android") || (catalog == null && directConnection && !hasOpenAiKey) || phoneFallback
    val usingDirectOpenAi get() = directConnection && hasOpenAiKey && !phoneFallback

    fun summarizeTaskTitle(message: String, context: String = ""): String? {
        if (!usingDirectOpenAi) return null
        val key = cachedOpenAiKey?.takeIf { it.isNotBlank() } ?: return null
        return openAiClient.summarizeTaskTitle(key, message, context)
    }

    /** Speech is independent of T3 routing. Changing it must never rotate a device secret,
     * discard the primary thread or replay an utterance in a different speech engine. */
    fun usePhoneVoice(enabled: Boolean) {
        if (call != null || starting || pairing || catalog == null) return
        if (catalog?.mode == "android" && !enabled) return
        phoneFallback = enabled
        prefs.edit().putBoolean("phoneFallback", enabled).apply()
        markAndroidVoice(enabled)
        if (enabled) instantManager?.discard() else maybeWarmInstantConnect()
        error = null
        notifyUi()
    }

    fun setInstantConnect(enabled: Boolean) {
        instantConnectEnabled = enabled
        prefs.edit().putBoolean("instantConnect", enabled).apply()
        instantManager?.setEnabled(enabled)
        if (enabled) maybeWarmInstantConnect()
        notifyUi()
    }

    fun invalidateInstantConnect() {
        instantManager?.discard()
        maybeWarmInstantConnect()
    }

    private fun currentInstantConfig(): InstantConfig? {
        val c = catalog ?: return null
        if (!directConnection || phoneFallback || c.mode != "api") return null
        val key = cachedOpenAiKey ?: return null
        val model = speech.model?.takeIf { it in OpenAiLiveClient.liveModels } ?: LIVE_12
        val standby = costs.policy.standbyIdleSec.takeIf { it in 5..60 }
        val video = c.liveVideo && model == LIVE_12
        val resolvedVoice = voice.takeIf { it in OpenAiLiveClient.voiceIds } ?: OpenAiLiveClient.DEFAULT_VOICE
        return InstantConfig(
            keyFingerprint = OpenAiKeyStore.fingerprint(key),
            voice = resolvedVoice,
            direct = projectConversation,
            model = model,
            speechSignature = speech.forSession().toString(),
            video = video,
            standbyIdleSec = standby,
            dcid = OpenAiLiveClient.DEFAULT_DCID,
        )
    }

    fun maybeWarmInstantConnect() {
        val manager = instantManager ?: return
        val key = cachedOpenAiKey ?: return
        if (!foreground || call != null || starting || pairing || !instantConnectEnabled) return
        val config = currentInstantConfig() ?: return
        manager.warm(key, config, speech)
    }

    fun takeInstantPeer(): PreparedCall<out ActivatablePeer>? {
        val config = currentInstantConfig() ?: return null
        return instantManager?.takeIfReady(config)
    }

    fun setOpenAiKey(rawKey: String, done: (Result<KeyCheckResult>) -> Unit) {
        if (call != null || starting) {
            done(Result.failure(Problem("busy", "Beende vor der Änderung das laufende Gespräch.")))
            return
        }
        val cleaned = try {
            OpenAiKeyStore.validateKey(rawKey)
        } catch (e: IllegalArgumentException) {
            done(Result.failure(Problem("openai_key", e.message ?: "Ungültiger API-Schlüssel.")))
            return
        }
        async({
            val check = openAiClient.validateKey(cleaned)
            keyStore.save(cleaned)
            check
        }) { result ->
            result.onSuccess {
                cachedOpenAiKey = cleaned
                phoneFallback = false
                prefs.edit().putBoolean("phoneFallback", false).apply()
                markAndroidVoice(false)
                val current = catalog
                if (directConnection && current != null && current.mode != "api") {
                    useCatalog(current.copy(
                        mode = "api",
                        voices = OpenAiLiveClient.voiceIds,
                        liveModels = OpenAiLiveClient.liveModels,
                        liveVideo = true,
                        frameCheck = false,
                    ))
                }
                if (directConnection) {
                    refresh(fresh = true)
                }
                notifyUi()
            }
            done(result)
        }
    }

    fun clearOpenAiKey() {
        if (call != null || starting) return
        instantManager?.discard()
        runCatching { keyStore.clear() }
        cachedOpenAiKey = null
        val current = catalog
        if (directConnection && current != null && current.mode == "api") {
            useCatalog(current.copy(
                mode = "android",
                voices = listOf("android"),
                liveModels = emptyList(),
                liveVideo = false,
                frameCheck = false,
            ))
        }
        if (directConnection) {
            markAndroidVoice(true)
            refresh(fresh = true)
        }
        notifyUi()
    }
    fun cameraControl(mode: String?): CameraControl =
        CameraControl.entries.find { it.name == prefs.getString("camera-$mode", null) } ?: CameraControl.ASK

    // Older camera permissions covered manual snapshots only. Never infer consent to
    // automatic checks from an Android permission or the old voice/touch preference.
    val automaticCamera: Boolean?
        get() = if (prefs.contains("autoCameraChecks")) prefs.getBoolean("autoCameraChecks", false) else null

    fun cameraControl(mode: String?, control: CameraControl, automatic: Boolean? = null) {
        prefs.edit().putString("camera-$mode", control.name).apply {
            if (mode == "chatgpt" && automatic != null) putBoolean("autoCameraChecks", automatic)
        }.apply()
    }

    var speech = Speech()
        private set
    var voiceName: String? = null
    var autoSettle = "lookups"
        private set
    var forwardAll = false
        private set
    var changed: (() -> Unit)? = null
    var meter: ((Float, Boolean) -> Unit)? = null
    val bars = mutableSetOf<CompactBar>()
    private var foregroundRelease: Runnable? = null
    var foreground = false
        set(value) {
            if (value) cancelForegroundRelease()
            if (value == field) return
            field = value
            if (value) {
                instantManager?.foregrounded()
                maybeWarmInstantConnect()
            } else {
                resumed = false
                instantManager?.backgrounded()
            }
            overlayChanged?.invoke()
            assistantChanged?.invoke()
        }
    var resumed = false
        set(value) {
            if (value == field) return
            field = value
            assistantChanged?.invoke()
        }
    val screenVisible get() = foreground && resumed

    fun cancelForegroundRelease() {
        foregroundRelease?.let(main::removeCallbacks)
        foregroundRelease = null
    }

    /** Avoid a stale foreground flag if a configuration-change stop is never followed by a new onStart(). */
    fun releaseForegroundIfUnclaimed() {
        cancelForegroundRelease()
        val task = Runnable {
            foregroundRelease = null
            if (changed == null) {
                resumed = false
                foreground = false
            }
        }
        foregroundRelease = task
        main.postDelayed(task, 1200)
    }
    var assistantVisible = false
        set(value) { field = value; overlayChanged?.invoke() }
    var floatingVisible = false
    var boost = SpeakerBoost.OFF
        private set
    var compact = true
        private set
    var floating = true
        private set
    var overlayChanged: (() -> Unit)? = null
    var assistantChanged: (() -> Unit)? = null
    fun reportLevel(value: Float, remote: Boolean = false) {
        meter?.invoke(value, remote)
        bars.forEach { it.orbit.level(value, remote) }
    }
    private var refreshing = false
    private var afterCall: Catalog? = null
    private var catalogRequest = 0
    // A one-off task may target another project without overwriting the ongoing conversation.
    private var sideProject: String? = null
    var sideNext: Boolean
        get() = sideProject != null
        set(value) { sideProject = if (value) target?.projectId ?: projectId else null }
    val destinationProject get() = sideProject ?: target?.projectId ?: projectId
    val hasMainSupport get() = catalog?.mainThreads != null
    val mainId get() = catalog?.mainThreads?.get(projectId)
    val free get() = target == null && !sideNext && catalog?.isFree(projectId) == true
    val projectConversation get() = if (hasMainSupport) !free else forwardAll
    val current get() = Selection(destinationProject, agent, target?.id?.takeUnless { sideNext }, autoSettle,
        when {
            !hasMainSupport -> null
            sideNext -> "side"
            else -> "project"
        }, fallbackProject.takeIf { destinationProject == "auto" && it.isNotBlank() && it != catalog?.defaultProject },
        defaultEffort.takeIf { agent == null })
    fun rememberMain(project: String, thread: String?) {
        val c = catalog ?: return
        val ids = c.mainThreads ?: return
        val updated = if (thread == null) ids - project else ids + (project to thread)
        catalog = c.copy(mainThreads = updated)
        afterCall = afterCall?.copy(mainThreads = updated)
        notifyUi()
    }
    fun setMain(project: String, thread: String?, done: (Throwable?) -> Unit) {
        val client = api ?: return
        val token = epoch
        async({ client.setMain(project, thread) }) { result ->
            if (token != epoch) return@async
            if (result.isSuccess) {
                rememberMain(project, thread)
                chooseProject(project)
            }
            done(result.exceptionOrNull())
        }
    }
    fun newSideJob(project: String = destinationProject) {
        sideProject = project
        call?.targetChanged()
        notifyUi()
    }
    fun clearTemporaryTarget() {
        target = null
        sideNext = false
    }
    fun returnToDefault() {
        if (call == null && !starting) {
            afterCall?.let(::useCatalog)
            afterCall = null
        }
        clearTemporaryTarget()
        if (catalog != null) projectId = startProject
    }
    fun chooseDefault(id: String?, automatic: Boolean = autoRoute) {
        val c = catalog ?: return
        require(id == null || c.projects.any { it.id == id })
        preferredProject = id
        autoRoute = automatic && !c.isFree(configuredProject)
        prefs.edit().remove("project").putString("defaultProject", id).putBoolean("autoRoute", autoRoute).apply()
        if (call == null && !starting) returnToDefault()
        notifyUi()
    }
    val paired get() = api != null

    /** Coalesce duplicate Android callbacks, but allow a new invocation as soon as the last call ends. */
    fun start(context: Context) {
        if (call != null || starting || pairing) return
        VoiceTiming.begin()
        if (!androidVoice) RtcPeer.warm(context, factory = true)
        val ticket = Any()
        startTicket = ticket
        blockedStart = false
        error = null
        try {
            CallService.action(context, CallService.START)
        } catch (failure: RuntimeException) {
            startTicket = null
            throw failure
        }
        main.postDelayed({
            if (startTicket === ticket) {
                startTicket = null
                blockedStart = true
                error = "Android hat den Mikrofonstart nicht bestätigt. Bitte noch einmal starten."
                notifyUi()
            }
        }, 5000)
    }

    fun serviceStarted() { startTicket = null }

    fun initialize(context: Context) {
        val app = context.applicationContext
        if (application === app) return
        application = app
        if (!app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).getBoolean("androidVoice", false))
            RtcPeer.warm(app, factory = true)
        loading = true
        store = DeviceStore(app)
        keyStore = OpenAiKeyStore(app)
        costs = CostTracker(app)
        prefs = app.getSharedPreferences("talk", Context.MODE_PRIVATE)
        instantConnectEnabled = prefs.getBoolean("instantConnect", true)
        boost = SpeakerBoost.fromDb(prefs.getInt("speakerBoost", 0))
        compact = prefs.getBoolean("compact", true)
        floating = prefs.getBoolean("floating", true)
        instantManager = InstantConnectManager(
            createPeer = { RtcPeer.createInstant(app) },
            signalling = openAiClient.asInstantSignalling(),
            executor = object : InstantExecutor {
                override fun <T> run(work: () -> T, done: (Result<T>) -> Unit) = async(work, done)
            },
            schedule = { delayMs, task ->
                val runnable = Runnable { task() }
                val token = Any()
                instantTokens[token] = runnable
                main.postDelayed(runnable, delayMs)
                token
            },
            cancelScheduled = { token ->
                instantTokens.remove(token)?.let(main::removeCallbacks)
            },
            onStateChanged = { notifyUi() },
        ).also { it.setEnabled(instantConnectEnabled) }
        val token = ++epoch
        async({
            cachedOpenAiKey = keyStore.load()
            store.load()?.let { credentials ->
                if (credentials.direct) directClient(credentials) to null
                else {
                    val client = Gateway(credentials, BootstrapCache(prefs, credentials))
                    client to client.cachedCatalog()
                }
            }
        }) { result ->
            if (token != epoch) return@async
            loading = false
            val restored = result.getOrNull()
            api = restored?.first
            restored?.second?.let(::useCatalog)
            result.exceptionOrNull()?.let { error = it.display() }
            if (paired) refresh() else notifyUi()
        }
    }

    var notificationChanged: (() -> Unit)? = null

    fun notifyUi() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post(::notifyUi)
            return
        }
        notificationChanged?.invoke()
        changed?.invoke()
        assistantChanged?.invoke()
        bars.toList().forEach { it.render() }
    }

    private fun directClient(credentials: DeviceCredentials) = DirectApi(
        device = credentials,
        store = EncryptedDirectStore(checkNotNull(application).getSharedPreferences("direct", Context.MODE_PRIVATE), credentials),
        openAiKey = { cachedOpenAiKey },
        liveClient = openAiClient,
        standbyIdleSec = { costs.policy.standbyIdleSec.takeIf { it in 5..60 } },
        useWarpDcid = { true },
    )

    private fun markAndroidVoice(active: Boolean) {
        application?.getSharedPreferences("onboarding", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("androidVoice", active)?.apply()
    }

    /** The browser owns T3 approval. Only loopback code exchange runs here. An old pairing
     * remains usable on browser cancellation, a rejected grant or failed discovery. */
    fun signIn(url: String, browser: (String) -> Unit) {
        if (pairing || loading || starting || call != null) return
        val attempt = T3Login()
        login = attempt
        pairing = true
        error = null
        val token = ++epoch
        refreshing = false
        notifyUi()
        fun fail(problem: Throwable) {
            if (token != epoch) return
            attempt.cancel()
            login = null
            pairing = false
            error = problem.display()
            notifyUi()
        }
        async({ attempt.begin(url) }) prepare@{ start ->
            if (token != epoch) return@prepare
            val endpoint = start.getOrElse { return@prepare fail(it) }
            try { browser(endpoint) } catch (_: RuntimeException) {
                return@prepare fail(Problem("browser", "Bitte installiere oder öffne einen Browser und versuche es erneut."))
            }
            // Do not retain the Activity while the browser is in front, or commit a late
            // callback if the user has cancelled and begun a different sign-in.
            async({
                val credentials = attempt.finish()
                val client = directClient(credentials)
                try { client to client.catalog() }
                catch (t: Exception) { runCatching { client.revoke() }; throw t }
            }) approve@{ result ->
                if (token != epoch) {
                    result.getOrNull()?.first?.let { unused -> async({ unused.revoke() }) {} }
                    return@approve
                }
                val (client, data) = result.getOrElse { return@approve fail(it) }
                login = null
                notifyUi()
                async({
                    try { store.save(client.address, client.device.token, direct = true) }
                    catch (_: Exception) {
                        runCatching { client.revoke() }
                        throw Problem("keystore", "Android konnte die Verbindung nicht sicher speichern.")
                    }
                }) commit@{ persisted ->
                    if (token != epoch) return@commit
                    persisted.exceptionOrNull()?.let { return@commit fail(it) }
                    val previous = api
                    pairing = false
                    resetCatalog()
                    api = client
                    markAndroidVoice(!hasOpenAiKey)
                    useCatalog(data)
                    pendingSetupContinue = !hasOpenAiKey
                    notifyUi()
                    refreshJobs()
                    maybeWarmInstantConnect()
                    if (previous is DirectApi && previous.device != client.device) async({ previous.revoke() }) {}
                }
            }
        }
    }

    fun cancelLogin() {
        val attempt = login ?: return
        ++epoch
        login = null
        pairing = false
        pendingSetupContinue = false
        error = null
        attempt.cancel()
        notifyUi()
    }

    fun pair(data: PairingData) {
        if (pairing || call != null || starting) return
        pairing = true
        pendingSetupContinue = false
        error = null
        val token = ++epoch
        notifyUi()
        async({
            val credentials = Gateway.pair(data)
            val client = Gateway(credentials, BootstrapCache(prefs, credentials))
            try {
                store.save(credentials.baseUrl, credentials.token)
            } catch (e: Exception) {
                runCatching { client.revoke() }
                throw Problem("keystore", "Android konnte die Verbindung nicht sicher speichern.")
            }
            client
        }) { result ->
            if (token != epoch) return@async
            pairing = false
            loading = false
            result.fold({ client ->
                val previous = api
                resetCatalog()
                api = client
                markAndroidVoice(false)
                if (previous is DirectApi) async({ previous.revoke() }) {}
                refresh()
            }, { error = it.display(); notifyUi() })
        }
    }

    fun disconnect() {
        val client = api ?: return
        if (call != null || starting || pairing || loading) return
        loading = true
        val token = ++epoch
        notifyUi()
        async({
            try { client.revoke() } catch (p: Problem) { if (p.code != "unpaired") throw p }
            store.clear()
        }) { result ->
            if (token != epoch) return@async
            loading = false
            result.fold({
                api = null
                resetCatalog()
                markAndroidVoice(false)
                pendingSetupContinue = false
                error = null
            }, { error = it.display() })
            notifyUi()
        }
    }

    private fun resetCatalog() {
        // Device audio, API key, cost history and display choices survive T3 server changes.
        instantManager?.discard()
        prefs.edit().clear().putInt("speakerBoost", boost.db).putBoolean("compact", compact)
            .putBoolean("floating", floating).putBoolean("instantConnect", instantConnectEnabled).apply()
        clearTemporaryTarget()
        jobs = emptyList()
        previous = null
        activeCount = 0
        projectId = ""
        preferredProject = null
        autoRoute = false
        agent = null
        defaultEffort = DEFAULT_EFFORT_LOWEST
        voice = "default"
        speech = Speech()
        voiceName = null
        autoSettle = "lookups"
        forwardAll = false
        phoneFallback = false
        catalog = null
        afterCall = null
        refreshing = false
    }

    private fun useCatalog(c: Catalog) {
        catalog = c
        phoneFallback = c.mode != "android" && prefs.getBoolean("phoneFallback", false)
        // Keep the user's pre-0.3 pinned choice on upgrade. Subsequent project switches
        // affect the current conversation only. A removed project falls back to T3.
        val saved = prefs.getString("defaultProject", null) ?: prefs.getString("project", null)
        preferredProject = saved?.takeIf { id -> c.projects.any { it.id == id } }
        autoRoute = prefs.getBoolean("autoRoute", saved == "auto") && !c.isFree(configuredProject)
        if (call == null && !starting && projectId != "auto" && c.projects.none { it.id == projectId })
            projectId = startProject
        agent = c.models.firstOrNull {
            it.model == prefs.getString("model", null) && it.provider == prefs.getString("provider", null)
        }?.let { model ->
            model.copy(effort = prefs.getString("effort", null)?.takeIf { it in model.levels })
        }
        defaultEffort = prefs.getString("defaultEffort", null)?.trim()?.takeIf(String::isNotEmpty) ?: DEFAULT_EFFORT_LOWEST
        voice = prefs.getString("voice", null)?.takeIf { it in c.voices } ?: c.voices.first()
        speech = Speech.read(prefs.getString("speech", null), c.liveModels)
        autoSettle = prefs.getString("autoSettle", null)?.takeIf { it in settleModes } ?: "lookups"
        forwardAll = c.mode == "chatgpt" && prefs.getBoolean("forwardAll", false)
        if (c.mode == "api" && directConnection && !phoneFallback) {
            markAndroidVoice(false)
            maybeWarmInstantConnect()
        }
    }

    private class ProjectLoad(val client: TalkApi, val generation: Int, val request: Int) {
        val listeners = mutableListOf<(Boolean) -> Unit>()
    }
    private var projectLoad: ProjectLoad? = null

    /** Shared by the picker, foreground refresh and spoken switches. Never restart audio,
     * reapply preferences or invalidate a usable snapshot on a transient failure. */
    fun refreshProjects(done: ((Boolean) -> Unit)? = null) {
        val client = api
        if (client == null || catalog == null || pairing) {
            done?.invoke(false)
            return
        }
        val pending = projectLoad
        if (pending != null && pending.client === client && pending.generation == epoch && pending.request == catalogRequest) {
            if (done != null) pending.listeners.add(done)
            return
        }
        val load = ProjectLoad(client, epoch, catalogRequest)
        projectLoad = load
        if (done != null) load.listeners.add(done)
        async({ if (client is DirectApi) client.refreshProjectsOnly() else client.freshCatalog() }) { result ->
            if (projectLoad === load) projectLoad = null
            val current = catalog
            val fresh = result.getOrNull()
            if (current == null || client !== api || load.generation != epoch || load.request != catalogRequest ||
                fresh == null || fresh.projects.none { it.id == fresh.defaultProject }) {
                load.listeners.forEach { it(false) }
                return@async
            }
            // Only import main bindings for newly discovered projects. Existing bindings
            // may have changed locally while this request was on the wire.
            fun Catalog.updated(): Catalog {
                val known = projects.mapTo(mutableSetOf()) { it.id }
                val added = fresh.mainThreads.orEmpty().filterKeys { it !in known }
                return copy(projects = fresh.projects, mainThreads = mainThreads?.plus(added),
                    defaultProject = defaultProject.takeIf { id -> fresh.projects.any { it.id == id } } ?: fresh.defaultProject)
            }
            catalog = current.updated()
            afterCall = afterCall?.updated()
            if (call == null && !starting && projectId != "auto" && fresh.projects.none { it.id == projectId })
                projectId = startProject
            notifyUi()
            load.listeners.forEach { it(true) }
        }
    }

    fun refresh(fresh: Boolean = false) {
        val client = api ?: return
        val token = epoch
        val request = ++catalogRequest
        val initial = catalog?.mainThreads
        val initialProjects = catalog?.projects
        loading = catalog == null || projectId.isEmpty()
        error = null
        notifyUi()
        async({ if (fresh) client.freshCatalog() else client.catalog() }) { result ->
            if (token != epoch || request != catalogRequest) return@async
            loading = false
            result.fold({ c ->
                // A late response cannot move an in-flight call or replace a main just created.
                val current = catalog?.mainThreads
                val projects = catalog?.projects?.takeIf { it !== initialProjects } ?: c.projects
                val next = c.copy(projects = projects, mainThreads = if (current != initial && current != null) current else c.mainThreads)
                if (call == null && !starting) {
                    afterCall = null
                    useCatalog(next)
                } else {
                    afterCall = next
                    catalog = catalog?.copy(projects = next.projects)
                }
                refreshJobs()
            }, {
                if (it is Problem && it.code == "unpaired") {
                    api = null
                    resetCatalog()
                    markAndroidVoice(false)
                    if (client is Gateway) async({ store.clearIf(client.device) }) {}
                    if (client is DirectApi) async({
                        try { client.forget() } finally { store.clearIf(client.device) }
                    }) {}
                }
                error = it.display()
            })
            notifyUi()
        }
    }

    fun refreshJobs() {
        val client = api ?: return
        if (refreshing) return
        refreshing = true
        val token = epoch
        async({ client.threads() }) { result ->
            if (token != epoch) return@async
            refreshing = false
            result.onSuccess {
                jobs = it.jobs
                call?.jobs?.refreshTitles(it.jobs)
                if (call == null) previous?.let { conversation ->
                    conversation.refresh(it.jobs)
                    // The first page may no longer include a completed job, or the thread
                    // may already have a different run. Resolve those exact ids after hangup.
                    conversation.missing(it.jobs).forEach { key ->
                        async({ client.detail(key.thread, key.run) }) done@{ detail ->
                            if (token != epoch || previous !== conversation || call != null) return@done
                            detail.fold(
                                { job -> conversation.observed(key, job) },
                                { error ->
                                    if (error is Problem && error.code in setOf("run_missing", "t3_not_found", "t3_forbidden")) {
                                        conversation.unavailable(key)
                                    }
                                },
                            )
                            notifyUi()
                        }
                    }
                }
                activeCount = it.active
                notifyUi()
            }
        }
    }

    fun chooseProject(id: String) {
        projectId = id
        selectThread(null)
        invalidateInstantConnect()
    }
    fun selectThread(job: Job?) {
        target = job
        sideNext = false
        call?.targetChanged()
        invalidateInstantConnect()
        notifyUi()
    }
    fun chooseAgent(value: Agent?) {
        agent = value
        prefs.edit().putString("model", value?.model).putString("provider", value?.provider)
            .putString("effort", value?.effort).apply()
        notifyUi()
    }
    fun chooseDefaultEffort(value: String) {
        val normalized = value.trim().ifEmpty { DEFAULT_EFFORT_LOWEST }
        agent = null
        defaultEffort = normalized
        prefs.edit().remove("model").remove("provider").remove("effort")
            .putString("defaultEffort", normalized).apply()
        notifyUi()
    }
    fun layout(small: Boolean = compact, acrossApps: Boolean = floating) {
        compact = small
        floating = acrossApps
        prefs.edit().putBoolean("compact", small).putBoolean("floating", acrossApps).apply()
        overlayChanged?.invoke()
        notifyUi()
    }
    fun chooseBoost(value: SpeakerBoost) {
        boost = value
        prefs.edit().putInt("speakerBoost", value.db).apply()
        call?.applySpeakerBoost()
        notifyUi()
    }
    fun chooseSpeech(value: Speech) {
        speech = value
        prefs.edit().putString("speech", value.save()).apply()
        invalidateInstantConnect()
        notifyUi()
    }
    fun settle(value: String) {
        require(value in settleModes)
        autoSettle = value
        prefs.edit().putString("autoSettle", value).apply()
        notifyUi()
    }
    fun chooseVoice(value: String) {
        voice = value
        prefs.edit().putString("voice", value).apply()
        invalidateInstantConnect()
        notifyUi()
    }
    fun forwardEveryTurn(value: Boolean) {
        forwardAll = value
        prefs.edit().putBoolean("forwardAll", value).apply()
        notifyUi()
    }
}
