package dev.t3talk

import android.content.Context
import dev.t3talk.security.DeviceStore
import dev.t3talk.security.PairingData

/** App-process state. Only preferences and an encrypted device credential survive process death. */
internal object Talk {
    private lateinit var store: DeviceStore
    private lateinit var prefs: android.content.SharedPreferences
    private var initialized = false
    private var epoch = 0
    var loading = true
    var pairing = false
    var api: TalkApi? = null
    var catalog: Catalog? = null
    var call: LiveCall? = null
    var jobs: List<Job> = emptyList()
    var activeCount = 0
    var error: String? = null
    var target: Job? = null
    var lastHeard = ""
    var projectId = ""
    var agent: Agent? = null
    var voice = "default"
    var forwardAll = false
        private set
    var changed: (() -> Unit)? = null
    var meter: ((Float) -> Unit)? = null
    private var refreshing = false
    val current get() = Selection(target?.projectId ?: projectId, agent, target?.id)
    val paired get() = api != null

    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        store = DeviceStore(context.applicationContext)
        prefs = context.getSharedPreferences("talk", Context.MODE_PRIVATE)
        val token = epoch
        async({ store.load() }) { result ->
            if (token != epoch) return@async
            loading = false
            api = result.getOrNull()?.let { Gateway(it) }
            if (paired) refresh() else notifyUi()
        }
    }

    fun notifyUi() { changed?.invoke() }

    fun pair(data: PairingData) {
        if (pairing || call != null) return
        pairing = true
        error = null
        val token = ++epoch
        notifyUi()
        async({
            val credentials = Gateway.pair(data)
            val client = Gateway(credentials)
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
                resetCatalog()
                api = client
                refresh()
            }, { error = it.display(); notifyUi() })
        }
    }

    fun disconnect() {
        val client = api ?: return
        if (call != null) return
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
                error = null
            }, { error = it.display() })
            notifyUi()
        }
    }

    private fun resetCatalog() {
        prefs.edit().clear().apply()
        target = null
        jobs = emptyList()
        activeCount = 0
        projectId = ""
        agent = null
        voice = "default"
        forwardAll = false
        catalog = null
        lastHeard = ""
        refreshing = false
    }

    fun refresh() {
        val client = api ?: return
        val token = epoch
        loading = true
        error = null
        notifyUi()
        async({ client.catalog() }) { result ->
            if (token != epoch) return@async
            loading = false
            result.fold({ c ->
                catalog = c
                val saved = prefs.getString("project", null)
                projectId = saved?.takeIf { id -> id == "auto" || c.projects.any { it.id == id } } ?: c.defaultProject
                agent = c.models.firstOrNull {
                    it.model == prefs.getString("model", null) && it.provider == prefs.getString("provider", null)
                }?.let { model ->
                    model.copy(effort = prefs.getString("effort", null)?.takeIf { it in model.levels })
                }
                voice = prefs.getString("voice", null)?.takeIf { it in c.voices } ?: c.voices.first()
                forwardAll = c.mode == "chatgpt" && prefs.getBoolean("forwardAll", false)
                refreshJobs()
            }, {
                if (it is Problem && it.code == "unpaired") {
                    api = null
                    resetCatalog()
                    async({ store.clear() }) {}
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
                activeCount = it.active
                notifyUi()
            }
        }
    }

    fun chooseProject(id: String) {
        projectId = id
        prefs.edit().putString("project", id).apply()
        selectThread(null)
    }
    fun selectThread(job: Job?) {
        target = job
        call?.targetChanged()
        notifyUi()
    }
    fun chooseAgent(value: Agent?) {
        agent = value
        prefs.edit().putString("model", value?.model).putString("provider", value?.provider)
            .putString("effort", value?.effort).apply()
        notifyUi()
    }
    fun chooseVoice(value: String) {
        voice = value
        prefs.edit().putString("voice", value).apply()
        notifyUi()
    }
    fun forwardEveryTurn(value: Boolean) {
        forwardAll = value
        prefs.edit().putBoolean("forwardAll", value).apply()
        notifyUi()
    }
}
