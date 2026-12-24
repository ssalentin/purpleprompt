package dev.t3talk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EffortTest {
    @Test fun lowestEffortPicksLowestRankedConcreteLevel() {
        assertEquals("low", lowestEffort(listOf("low", "medium", "high", "xhigh")))
        assertEquals("normal", lowestEffort(listOf("high", "normal")))
        assertEquals("low", lowestEffort(listOf("auto", "low", "medium", "high")))
        assertEquals("none", lowestEffort(listOf("t3:default", "none", "low", "high", "max")))
        assertEquals("minimal", lowestEffort(listOf("minimal", "low", "medium")))
        assertEquals("fast", lowestEffort(listOf("auto", "fast", "deep")))
        assertNull(lowestEffort(listOf("auto", "t3:default", "default")))
        assertNull(lowestEffort(emptyList()))
    }

    @Test fun resolveDefaultEffortHandlesLowestProjectExactAndClosest() {
        val levels = listOf("low", "medium", "high")
        assertNull(resolveDefaultEffort(null, levels))
        assertNull(resolveDefaultEffort("", levels))
        assertNull(resolveDefaultEffort(DEFAULT_EFFORT_PROJECT, levels))
        assertEquals("low", resolveDefaultEffort(DEFAULT_EFFORT_LOWEST, levels))
        assertEquals("high", resolveDefaultEffort("HIGH", levels))
        assertEquals("high", resolveDefaultEffort("xhigh", levels))
        assertEquals("low", resolveDefaultEffort("minimal", levels))
        // Tie between low (rank 2) and high (rank 4) for medium (rank 3) prefers lower effort.
        assertEquals("low", resolveDefaultEffort("medium", listOf("t3:default", "none", "low", "high", "max")))
        assertNull(resolveDefaultEffort("custom-unknown", levels))
        assertNull(resolveDefaultEffort(DEFAULT_EFFORT_LOWEST, emptyList()))
    }

    @Test fun parseDefaultModelSupportsArrayAndObjectOptions() {
        val arrayStyle = JSONObject(
            """{"instanceId":"antigravity","model":"gemini-4-neon","options":[{"id":"thought_level","value":"medium"},{"id":"fast","value":true}]}""",
        )
        val parsedArray = parseDefaultModel(arrayStyle)!!
        assertEquals("antigravity", parsedArray.provider)
        assertEquals("gemini-4-neon", parsedArray.model)
        assertEquals(mapOf("thought_level" to "medium", "fast" to true), parsedArray.options)

        val objectStyle = JSONObject(
            """{"provider":"codex","model":"gpt-6.3-astra","options":{"reasoningEffort":"high","serviceTier":"priority"}}""",
        )
        val parsedObj = parseDefaultModel(objectStyle)!!
        assertEquals("codex", parsedObj.provider)
        assertEquals("gpt-6.3-astra", parsedObj.model)
        assertEquals(mapOf("reasoningEffort" to "high", "serviceTier" to "priority"), parsedObj.options)

        assertNull(parseDefaultModel(JSONObject("""{"instanceId":"codex"}""")))
        assertNull(parseDefaultModel(null))
    }

    @Test fun selectEffortOptionPrefersPrimaryIdsAndAcceptsEffortVariants() {
        val primary = selectEffortOption(listOf(
            JSONObject("""{"id":"serviceTier","values":["default","priority"]}"""),
            JSONObject("""{"id":"reasoningEffort","values":["low","medium","high"],"default":"medium"}"""),
        ))
        assertEquals("reasoningEffort", primary?.optString("id"))

        val variant = selectEffortOption(listOf(
            JSONObject("""{"id":"variant","values":["t3:default","none","low","high","max"],"default":"t3:default"}"""),
        ))
        assertEquals("variant", variant?.optString("id"))

        val unrelatedVariant = selectEffortOption(listOf(
            JSONObject("""{"id":"variant","values":["alpha","beta"]}"""),
        ))
        assertNull(unrelatedVariant)
    }

    @Test fun availableEffortsDeduplicatesSortsAndSkipsMetaValues() {
        val models = listOf(
            Agent("codex", "m1", "M1", listOf("high", "low", "medium", "xhigh")),
            Agent("opencode", "m2", "M2", listOf("t3:default", "none", "low", "max")),
            Agent("fx", "m3", "M3", listOf("auto", "low", "medium")),
        )
        assertEquals(listOf("none", "low", "medium", "high", "xhigh", "max"), availableEfforts(models))
    }

    @Test fun mergeEffortOptionsPreservesOtherKeysAndOverridesEffort() {
        val merged = mergeEffortOptions(mapOf("serviceTier" to "priority", "reasoningEffort" to "high"), "reasoningEffort", "low")
        assertEquals("priority", merged.getString("serviceTier"))
        assertEquals("low", merged.getString("reasoningEffort"))
    }

    @Test fun labelsFormatGermanAndEnglish() {
        assertEquals("Standard · Niedrigste Stufe", defaultEffortDisplay(DEFAULT_EFFORT_LOWEST, english = false))
        assertEquals("Standard · Projektvorgabe", defaultEffortDisplay(DEFAULT_EFFORT_PROJECT, english = false))
        assertEquals("Standard · medium", defaultEffortDisplay("medium", english = false))
        assertEquals("Default · Lowest level", defaultEffortDisplay(DEFAULT_EFFORT_LOWEST, english = true))
        assertEquals("Default · Project default", defaultEffortDisplay(DEFAULT_EFFORT_PROJECT, english = true))
        assertEquals("Default · high", defaultEffortDisplay("high", english = true))
    }
}
