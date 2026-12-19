package dev.t3talk.costs

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class CostTrackerTest {
    private class MemoryCostStorage : CostStorage {
        private val map = mutableMapOf<String, String>()
        override fun read(key: String) = map[key]
        override fun write(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test fun estimateMatchesPublishedOpenAiRates() {
        // 2 min active + 1 min video = $0.10 + $0.02 = $0.12
        assertEquals(0.12, CostTracker.estimateUsd(120, 0, 60), 0.0001)
        // 1 min active + 1 min standby = $0.05 + $0.02 = $0.07
        assertEquals(0.07, CostTracker.estimateUsd(60, 60, 0), 0.0001)
        // Minimum 15s initialization charge when unconfirmed
        assertEquals(0.0125, CostTracker.estimateUsd(2, 0, 0, applyInitMinimum = true), 0.0001)
        assertEquals(0.0, CostTracker.estimateUsd(0, 0, 0, applyInitMinimum = false), 0.0001)
    }

    @Test fun callMeterDoesNotSumCumulativeUsageSnapshots() {
        var now = 1_797_700_000_000L
        val meter = CallMeter("call-1", now, "gpt-live-1.2", "fpA", instantConnect = true, clockMs = { now })
        meter.markConnected(now)
        meter.onVideo(true, now)
        now += 30_000L
        meter.onVideo(false, now)
        meter.onUsage(totalSec = 30.0, activeSec = 30.0, pausedSec = 0.0, isFinal = false)
        now += 30_000L
        meter.onUsage(totalSec = 60.0, activeSec = 45.0, pausedSec = 15.0, isFinal = true)
        val record = meter.finish(now)!!
        assertEquals(60L, record.durationSec)
        assertEquals(45L, record.activeSec)
        assertEquals(15L, record.pausedSec)
        assertEquals(30L, record.videoSec)
        assertTrue(record.confirmed)
        assertTrue(record.instantConnect)
        // 45s active ($0.0375) + 15s standby ($0.005) + 30s video ($0.01) = $0.0525
        assertEquals(0.0525, record.costUsd, 0.0001)
    }

    @Test fun trackerAggregatesPerKeyPersistsAndEnforcesBudgets() {
        val storage = MemoryCostStorage()
        val fixedNow = Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()
        val tracker = CostTracker(storage, { fixedNow }, ZoneOffset.UTC)
        tracker.updatePolicy(CostPolicy(dailyLimitUsd = 1.0, monthlyLimitUsd = 5.0, limitAction = LimitAction.CONFIRM))
        tracker.recordCall(CostRecord("a", fixedNow - 1000, 60, 60, 0, 0, 0.85, "gpt-live-1.2", "fpA", true, false))
        tracker.recordCall(CostRecord("b", fixedNow - 2000, 60, 60, 0, 0, 0.50, "gpt-live-1.2", "fpB", true, true))

        // Reload from storage verifies persistence
        val reloaded = CostTracker(storage, { fixedNow }, ZoneOffset.UTC)
        val onlyA = reloaded.summary("fpA")
        assertEquals(0.85, onlyA.todayUsd, 0.0001)
        assertEquals(1, onlyA.callCount)
        val all = reloaded.summary(null)
        assertEquals(1.35, all.todayUsd, 0.0001)
        assertEquals(2, all.callCount)

        // fpA is at 85% -> Warning
        assertTrue(reloaded.checkStartAllowance("fpA") is AllowanceResult.Warning)

        // Add $0.20 to fpA -> 105% -> NeedsConfirmation
        reloaded.recordCall(CostRecord("c", fixedNow - 500, 60, 60, 0, 0, 0.20, "gpt-live-1.2", "fpA", true, false))
        assertTrue(reloaded.checkStartAllowance("fpA") is AllowanceResult.NeedsConfirmation)

        reloaded.updatePolicy(reloaded.policy.copy(limitAction = LimitAction.BLOCK_OR_FALLBACK))
        assertTrue(reloaded.checkStartAllowance("fpA") is AllowanceResult.Blocked)

        // Overwriting same record ID updates rather than duplicates
        reloaded.recordCall(CostRecord("c", fixedNow - 500, 60, 60, 0, 0, 0.05, "gpt-live-1.2", "fpA", true, false))
        assertEquals(0.90, reloaded.summary("fpA").todayUsd, 0.0001)
    }
}
