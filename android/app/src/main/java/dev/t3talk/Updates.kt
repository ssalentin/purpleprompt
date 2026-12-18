package dev.t3talk

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.TextView
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ReleaseVersion> {
    override fun compareTo(other: ReleaseVersion) = compareValuesBy(this, other,
        ReleaseVersion::major, ReleaseVersion::minor, ReleaseVersion::patch)
    override fun toString() = "$major.$minor.$patch"

    companion object {
        private val stable = Regex("""(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})""")
        fun parse(text: String?): ReleaseVersion? {
            val (major, minor, patch) = stable.matchEntire(text ?: return null)?.destructured ?: return null
            return ReleaseVersion(major.toInt(), minor.toInt(), patch.toInt())
        }
    }
}

private const val releases = "https://github.com/ssalentin/purpleprompt/releases"

// This client has no access to the voice service, MCP credentials or device preferences.
internal object ReleaseFeed {
    private val http by lazy {
        OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).followRedirects(false)
            .followSslRedirects(false).retryOnConnectionFailure(false).build()
    }

    fun request(): Request = Request.Builder()
        .url("https://api.github.com/repos/ssalentin/purpleprompt/releases/latest")
        .header("Accept", "application/vnd.github+json").header("User-Agent", "Purple-Prompt").build()

    fun parse(data: JSONObject): ReleaseVersion {
        require(data.opt("draft") == false && data.opt("prerelease") == false)
        val tag = data.getString("tag_name")
        require(tag.startsWith("v"))
        return requireNotNull(ReleaseVersion.parse(tag.drop(1)))
    }

    fun latest(): ReleaseVersion = http.newCall(request()).execute().use { response ->
        check(response.code == 200)
        val body = response.body.source()
        check(!body.request(512 * 1024L + 1))
        parse(JSONObject(body.readUtf8()))
    }
}

private fun Context.versionStatus(version: ReleaseVersion, latest: ReleaseVersion?): String = when {
    latest == null -> version.toString()
    version < latest -> ui("$version · Update auf $latest verfügbar", "$version · Update to $latest available")
    version > latest -> ui("$version · Neuer als die Veröffentlichung", "$version · Ahead of the public release")
    else -> ui("$version · Aktuell", "$version · Up to date")
}

internal fun MainActivity.updates(fetch: () -> ReleaseVersion = ReleaseFeed::latest) {
    val panel = open("Updates")
    val box = panel.column
    val client = Talk.api?.takeUnless { Talk.directConnection }
    val app = requireNotNull(ReleaseVersion.parse(BuildConfig.VERSION_NAME.removeSuffix("-dev")))
    val appLabel = if (BuildConfig.DEBUG) "Android · Debug" else "Android"
    val versions = box.add(line(false))
    versions.add(row(R.drawable.phone, appLabel, BuildConfig.VERSION_NAME))
    val service = ui("Sprachdienst", "voice service")
    if (client != null) versions.add(row(R.drawable.link, service, ui("Noch nicht geprüft", "Not checked yet")))
    box.add(label(if (client == null) ui("Prüft die neueste stabile Version auf GitHub.", "Checks GitHub for the latest stable release.")
        else ui("Fragt GitHub nach der stabilen Version und den gekoppelten Dienst nach seiner Version.",
            "Checks GitHub for the stable release and asks the paired service for its version."), 14, soft), top = 10)
    box.add(label(ui("Keine automatische Installation. GitHub erhält keine Kopplungsdaten.",
        "Installation is manual. No pairing data is sent to GitHub."), 14, soft), top = 6)
    lateinit var check: TextView
    val links = line(false)
    check = box.add(button(ui("Nach Updates suchen", "Check for updates")) {
        if (client !== Talk.api?.takeUnless { Talk.directConnection }) return@button updates(fetch)
        check.isEnabled = false
        check.text = ui("Prüfe Versionen …", "Checking versions…")
        links.removeAllViews()
        var release: Result<ReleaseVersion>? = null
        var installed: Result<ReleaseVersion?>? = null
        fun render() {
            if (!panel.isShowing) return
            if (client !== Talk.api?.takeUnless { Talk.directConnection }) return updates(fetch)
            val latest = release?.getOrNull()
            val current = installed?.getOrNull()
            versions.removeAllViews()
            versions.add(row(R.drawable.phone, appLabel, versionStatus(app, latest)))
            if (client != null) {
                val detail = when {
                    installed == null -> ui("Prüfe Dienst …", "Checking service…")
                    installed?.isFailure == true -> ui("Nicht erreichbar. Öffne die Diagnose.", "Unavailable. Open Diagnostics.")
                    current == null -> ui("Version unbekannt. Ältere Dienste melden keine Version.",
                        "Version unknown. Older services do not report a version.")
                    else -> versionStatus(current, latest)
                }
                versions.add(row(R.drawable.link, service, detail))
            }
            links.removeAllViews()
            if (release != null) {
                if (latest == null) links.add(label(ui("GitHub konnte nicht geprüft werden. Prüfe dein Netz oder versuche es später.",
                    "Could not check GitHub. Check your network or try later."), 14, pink), top = 12)
                if (latest != null && client != null && (current == null || current < latest)) {
                    links.add(label(ui("Dienst aktualisieren? Nach dem Gespräch ./install.sh aus dem neuen Linux-Kit ausführen.",
                        "Updating the service? After the call, run ./install.sh from the new Linux kit."), 14, soft), top = 12)
                }
                val path = if (latest == null) "latest" else "tag/v$latest"
                links.add(row(R.drawable.link, ui("Release auf GitHub öffnen", "Open release on GitHub"),
                    latest?.let { "Purple Prompt $it · APK · Linux" }) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$releases/$path"))) }
                        .onFailure { toast(ui("Bitte einen Browser installieren.", "Please install a browser.")) }
                })
            }
            if (release != null && (client == null || installed != null)) {
                check.text = ui("Erneut prüfen", "Check again")
                check.isEnabled = true
            }
        }
        render()
        async(fetch) { release = it; render() }
        if (client != null) async({ ReleaseVersion.parse(client.serviceVersion()) }) { installed = it; render() }
    }, top = 18)
    box.add(links)
    panel.show()
}
