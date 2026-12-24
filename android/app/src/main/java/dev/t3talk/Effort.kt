package dev.t3talk

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal const val DEFAULT_EFFORT_LOWEST = "lowest"
internal const val DEFAULT_EFFORT_PROJECT = "default"

internal data class DefaultModel(
    val provider: String,
    val model: String,
    val options: Map<String, Any> = emptyMap(),
)

private val primaryEffortIds = setOf("thought_level", "reasoningEffort", "effort")
private val metaEfforts = setOf("auto", "default", "t3:default", "inherit")
private val effortRanks = mapOf(
    "none" to 0, "off" to 0,
    "minimal" to 1, "min" to 1,
    "low" to 2,
    "normal" to 3, "medium" to 3, "med" to 3, "balanced" to 3,
    "high" to 4,
    "xhigh" to 5, "very_high" to 5,
    "max" to 6,
    "ultra" to 7, "ultrathink" to 7,
    "persistent" to 8,
)

internal fun effortRank(level: String): Int? = effortRanks[level.trim().lowercase()]

internal fun isMetaEffort(level: String): Boolean = level.trim().lowercase() in metaEfforts

internal fun selectEffortOption(options: List<JSONObject>): JSONObject? {
    fun values(option: JSONObject): List<String> {
        val array = option.optJSONArray("values") ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.opt(it) as? String }.filter(String::isNotBlank)
    }
    val primary = options.firstOrNull { option ->
        (option.opt("id") as? String) in primaryEffortIds && values(option).isNotEmpty()
    }
    if (primary != null) return primary
    return options.firstOrNull { option ->
        (option.opt("id") as? String) == "variant" && values(option).any { effortRank(it) != null }
    }
}

internal fun parseDefaultModel(raw: JSONObject?): DefaultModel? {
    if (raw == null) return null
    val provider = ((raw.opt("instanceId") as? String) ?: (raw.opt("provider") as? String))?.trim()?.takeIf(String::isNotEmpty)
        ?: return null
    val model = (raw.opt("model") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val options = linkedMapOf<String, Any>()
    when (val opts = raw.opt("options")) {
        is JSONArray -> {
            for (i in 0 until opts.length()) {
                val entry = opts.optJSONObject(i) ?: continue
                val id = (entry.opt("id") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                val value = entry.opt("value")
                if (value is String || value is Boolean || value is Number) options[id] = value
            }
        }
        is JSONObject -> {
            val keys = opts.keys()
            while (keys.hasNext()) {
                val id = keys.next().trim()
                if (id.isEmpty()) continue
                val value = opts.opt(id)
                if (value is String || value is Boolean || value is Number) options[id] = value
            }
        }
    }
    return DefaultModel(provider, model, options)
}

internal fun lowestEffort(levels: List<String>): String? {
    val concrete = levels.filter { it.isNotBlank() && !isMetaEffort(it) }
    if (concrete.isEmpty()) return null
    var best: String? = null
    var bestRank = Int.MAX_VALUE
    for (level in concrete) {
        val rank = effortRank(level)
        if (rank != null && rank < bestRank) {
            bestRank = rank
            best = level
        }
    }
    return best ?: concrete.first()
}

internal fun resolveDefaultEffort(policy: String?, levels: List<String>): String? {
    val clean = policy?.trim()
    if (clean.isNullOrEmpty() || clean.equals(DEFAULT_EFFORT_PROJECT, ignoreCase = true) || levels.isEmpty()) return null
    if (clean.equals(DEFAULT_EFFORT_LOWEST, ignoreCase = true)) return lowestEffort(levels)
    levels.firstOrNull { it.equals(clean, ignoreCase = true) }?.let { return it }
    val targetRank = effortRank(clean) ?: return null
    val concrete = levels.filter { it.isNotBlank() && !isMetaEffort(it) }
    var best: String? = null
    var bestDiff = Int.MAX_VALUE
    var bestRank = Int.MAX_VALUE
    for (level in concrete) {
        val rank = effortRank(level) ?: continue
        val diff = abs(rank - targetRank)
        if (diff < bestDiff || (diff == bestDiff && rank < bestRank)) {
            bestDiff = diff
            bestRank = rank
            best = level
        }
    }
    return best
}

internal fun availableEfforts(models: List<Agent>): List<String> {
    val seen = linkedMapOf<String, String>()
    for (agent in models) {
        for (level in agent.levels) {
            val clean = level.trim()
            if (clean.isEmpty() || isMetaEffort(clean)) continue
            seen.putIfAbsent(clean.lowercase(), clean)
        }
    }
    return seen.values.sortedWith(compareBy<String> { effortRank(it) ?: Int.MAX_VALUE })
}

internal fun mergeEffortOptions(base: Map<String, Any>, effortId: String, level: String): JSONObject =
    JSONObject().apply {
        base.forEach { (key, value) -> put(key, value) }
        put(effortId, level)
    }

internal fun defaultEffortShortLabel(policy: String, english: Boolean = false): String = when (policy.lowercase()) {
    DEFAULT_EFFORT_LOWEST -> if (english) "Lowest level" else "Niedrigste Stufe"
    DEFAULT_EFFORT_PROJECT -> if (english) "Project default" else "Projektvorgabe"
    else -> policy
}

internal fun defaultEffortDisplay(policy: String, english: Boolean = false): String {
    val base = if (english) "Default" else "Standard"
    return "$base · ${defaultEffortShortLabel(policy, english)}"
}
