package dev.t3talk

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local-only ring buffer of assistant & overlay lifecycle steps for on-device
 * troubleshooting in Settings -> Diagnostics. Never stores prompts, URLs, keys,
 * account identifiers or audio. Safe to screenshot or share.
 */
internal object AssistantTrace {
    private const val PREFS = "assistant_trace"
    private const val KEY = "lines"
    private const val MAX_LINES = 14
    private const val OP_MIUI_BG_START = 10021
    private val lock = Any()
    private val entries = ArrayDeque<String>()
    private var loaded = false

    fun record(context: Context?, event: String) {
        val clean = event.replace('\n', ' ').trim().take(120)
        if (clean.isEmpty()) return
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date())
        val line = "$stamp $clean"
        synchronized(lock) {
            ensureLoadedLocked(context)
            entries.addLast(line)
            while (entries.size > MAX_LINES) entries.removeFirst()
            persistLocked(context)
        }
    }

    fun lines(context: Context?): List<String> = synchronized(lock) {
        ensureLoadedLocked(context)
        entries.toList()
    }

    fun clear(context: Context?) = synchronized(lock) {
        entries.clear()
        loaded = true
        context?.applicationContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.remove(KEY)?.apply()
    }

    private fun ensureLoadedLocked(context: Context?) {
        if (loaded || context == null) return
        loaded = true
        val saved = runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null)
        }.getOrNull().orEmpty()
        if (saved.isNotEmpty()) {
            saved.split('\n').filter(String::isNotBlank).takeLast(MAX_LINES).forEach(entries::addLast)
        }
    }

    private fun persistLocked(context: Context?) {
        if (context == null) return
        val joined = entries.joinToString("\n")
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, joined).apply()
        }
    }

    fun isXiaomiFamily(context: Context? = null): Boolean {
        val vendor = (Build.MANUFACTURER.orEmpty() + " " + Build.BRAND.orEmpty()).lowercase(Locale.ROOT)
        if ("xiaomi" in vendor || "redmi" in vendor || "poco" in vendor) return true
        if (context == null) return false
        return runCatching {
            context.packageManager.resolveActivity(xiaomiPermIntent(context), 0) != null
        }.getOrDefault(false)
    }

    /**
     * Xiaomi MIUI / HyperOS gates background overlays and background activity starts
     * behind proprietary AppOp 10021 ("Display pop-up windows while running in the background"),
     * independently of Android's standard Settings.canDrawOverlays().
     */
    fun xiaomiBackgroundPopupAllowed(context: Context): Boolean? {
        if (!isXiaomiFamily(context)) return null
        return runCatching {
            val ops = context.getSystemService(AppOpsManager::class.java) ?: return null
            val method = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            val mode = method.invoke(ops, OP_MIUI_BG_START, Process.myUid(), context.packageName) as? Int
                ?: return null
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrNull()
    }

    fun isBatteryUnrestricted(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    fun xiaomiPermIntent(context: Context): Intent = Intent("miui.intent.action.APP_PERM_EDITOR").apply {
        setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
        putExtra("extra_pkgname", context.packageName)
    }

    fun openXiaomiPermissions(context: Context): Boolean {
        val explicit = xiaomiPermIntent(context)
        if (runCatching { context.startActivity(explicit) }.isSuccess) return true
        val implicit = Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", context.packageName)
        if (runCatching { context.startActivity(implicit) }.isSuccess) return true
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        return runCatching { context.startActivity(fallback) }.isSuccess
    }

    fun openAppDetails(context: Context): Boolean = runCatching {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    }.isSuccess

    fun report(context: Context, isDefaultAssistant: Boolean): String {
        val xiaomi = isXiaomiFamily(context)
        val bgPopup = xiaomiBackgroundPopupAllowed(context)
        val header = buildList {
            add("Purple Prompt ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            add("Device: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            add("Role=${if (isDefaultAssistant) "assistant" else "none"} · Overlay=${context.overlayAllowed()} · Compact=${Talk.compact} · Floating=${Talk.floating}")
            add("BatteryUnrestricted=${isBatteryUnrestricted(context)}" +
                if (xiaomi) " · HyperOSBgPopup=${bgPopup?.toString() ?: "unknown"}" else "")
            add("State: paired=${Talk.paired} catalog=${Talk.catalog != null} call=${Talk.call != null} fg=${Talk.foreground} resumed=${Talk.resumed} vis=${Talk.assistantVisible} floatVis=${Talk.floatingVisible}")
        }
        val log = lines(context)
        return (header + "---" + if (log.isEmpty()) listOf("(no assistant events recorded yet)") else log).joinToString("\n")
    }
}
