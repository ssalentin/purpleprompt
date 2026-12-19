package dev.t3talk.live

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Normalized domain events decoded from the live voice wire channel.
 */
sealed interface LiveEvent {
    data class Started(val model: String? = null, val eagerness: String? = null, val sessionId: String? = null) : LiveEvent
    data class Closed(
        val reason: String? = null,
        val usageSeconds: Double? = null,
        val activeSeconds: Double? = null,
        val pausedSeconds: Double? = null,
    ) : LiveEvent
    data class Usage(
        val seconds: Double,
        val activeSeconds: Double? = null,
        val pausedSeconds: Double? = null,
        val contextRatio: Double? = null,
    ) : LiveEvent
    data class Standby(val paused: Boolean) : LiveEvent
    data class Failed(val code: String) : LiveEvent
    data class Transcript(val user: Boolean, val delta: String) : LiveEvent
    data class Delegate(val id: String, val turnId: String? = null) : LiveEvent
    data class UserTurn(val id: String, val text: String) : LiveEvent
}

/**
 * Pure JSON wire translator for both OpenAI API GPT-Live (`subscription = false`)
 * and ChatGPT Codex frameless bidi (`subscription = true`) voice sessions.
 *
 * Design and protocol assumptions:
 * - Strict protocol isolation per instance: [accept] parses common lifecycle/error events
 *   (`session.started`, `session.closed`, `error`) in both modes, API-only transcript/delegation
 *   events when `subscription = false`, and frameless-bidi events when `subscription = true`.
 * - Non-object, malformed, unknown, or non-client delegation payloads are ignored (`null`)
 *   without throwing or logging raw payloads/credentials.
 * - [LiveEvent.Delegate] is emitted only for `target == "client"` with a non-blank `id`
 *   (and `type == "delegation"`, required on subscription `item` and enforced when present
 *   on API `delegation`). Incoming events are deduplicated by non-blank `event_id`, and
 *   delegations are additionally deduplicated by delegation `id`, using bounded in-memory sets.
 * - [LiveEvent.Failed.code] is extracted strictly from machine-readable fields (`error.code`,
 *   top-level `code`, or `error.type`), falling back to `"unknown_error"`; free-form
 *   `error.message` text is never surfaced or logged.
 * - [feedback] chunks the text payload into UTF-8-safe slices of at most [MAX_FEEDBACK_CHUNK_BYTES]
 *   (500 bytes, matching Codex frameless bidi's `CONTEXT_APPEND_MAX_BYTES` and safely below
 *   OpenAI GPT-Live's 500-token limit), never splitting a Unicode code point / UTF-16 surrogate
 *   pair, and assigns every outgoing wire frame a unique `event_id`.
 * - Blank feedback text produces an empty list (no wire frames emitted). A null or blank
 *   `delegationId` maps to session-level context (`session.context.append` in subscription mode;
 *   explicit `"delegation_id": null` in API mode); non-blank IDs are forwarded unchanged and
 *   owned/validated per active session by the parent.
 * - Thread-safe for concurrent WebRTC data-channel callbacks and caller threads; keeps no
 *   permanent storage.
 */
class LiveWire(private val subscription: Boolean) {

    private val lock = Any()
    private val eventIdPrefix: String =
        "evt_${UUID.randomUUID().toString().replace("-", "").take(12)}_"
    private val eventSequence = AtomicLong(0L)
    private val seenEventIds = LinkedHashSet<String>()
    private val seenDelegationIds = LinkedHashSet<String>()

    /** Speakable context is a hint, not a pre-recorded clip. No fake user turn is injected. */
    fun greeting(text: String): String = if (subscription) encodeSubscriptionFeedback(null, text, true)
        else JSONObject().put("type", "session.instructions.append").put("event_id", nextEventId())
            .put("delegation_id", JSONObject.NULL).put("content", text).toString()

    /** The user changed project in the middle of a call. Silent session context, never a fake user turn. */
    fun guidance(text: String): List<String> = if (subscription) feedback(null, text, false) else listOf(greeting(text))

    fun suppressAcknowledgement(id: String): String? =
        if (subscription) null else encodeApiFeedback(id, "", false)

    /**
     * Decodes a raw incoming JSON wire frame into a [LiveEvent], or `null` if the frame
     * is malformed, duplicated, or intentionally ignored.
     */
    fun accept(raw: String): LiveEvent? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null

        val json = try {
            JSONObject(trimmed)
        } catch (_: JSONException) {
            return null
        }

        val type = json.stringOrNull("type")?.takeIf { it.isNotBlank() } ?: return null
        val eventId = json.stringOrNull("event_id")?.takeIf { it.isNotBlank() }

        synchronized(lock) {
            if (eventId != null && !rememberUnique(seenEventIds, eventId, MAX_SEEN_EVENT_IDS)) {
                return null
            }

            return when (type) {
                EVENT_SESSION_STARTED -> {
                    // The API echoes settings. Codex may omit both. Never expose a raw
                    // session payload or an arbitrary provider string in diagnostics.
                    val session = json.optJSONObject("session")
                    LiveEvent.Started(
                        model = session?.stringOrNull("model")?.takeIf { LIVE_MODEL.matches(it) },
                        eagerness = session?.stringOrNull("speech_eagerness")?.takeIf { it in setOf("low", "medium", "high") },
                        sessionId = session?.stringOrNull("id")?.takeIf { it.isNotBlank() && it.length <= 128 },
                    )
                }
                EVENT_SESSION_CLOSED -> {
                    val usage = json.optJSONObject("usage")
                    LiveEvent.Closed(
                        reason = json.stringOrNull("reason")?.takeIf { it.isNotBlank() && it.length <= 64 },
                        usageSeconds = usage?.finiteNonNegative("seconds"),
                        activeSeconds = usage?.finiteNonNegative("active_seconds"),
                        pausedSeconds = usage?.finiteNonNegative("paused_seconds"),
                    )
                }
                EVENT_SESSION_USAGE -> {
                    val usage = json.optJSONObject("usage") ?: return null
                    val total = usage.finiteNonNegative("seconds") ?: return null
                    val ratio = json.optJSONObject("context_window")?.finiteNonNegative("usage_ratio")
                    LiveEvent.Usage(
                        seconds = total,
                        activeSeconds = usage.finiteNonNegative("active_seconds"),
                        pausedSeconds = usage.finiteNonNegative("paused_seconds"),
                        contextRatio = ratio,
                    )
                }
                EVENT_SESSION_PAUSED -> LiveEvent.Standby(paused = true)
                EVENT_SESSION_RESUMED -> LiveEvent.Standby(paused = false)
                EVENT_ERROR -> LiveEvent.Failed(extractErrorCode(json))
                else -> if (subscription) {
                    parseSubscriptionEvent(type, json)
                } else {
                    parseApiEvent(type, json)
                }
            }
        }
    }

    /**
     * Encodes feedback text into one or more outbound JSON wire frames, chunking the text
     * payload into UTF-8-safe segments of at most 500 bytes, each with a unique `event_id`.
     */
    fun feedback(delegationId: String?, text: String, speak: Boolean): List<String> {
        if (text.isBlank()) return emptyList()

        val normalizedDelegationId = delegationId?.takeIf { it.isNotBlank() }
        val chunks = chunkUtf8(text, MAX_FEEDBACK_CHUNK_BYTES)
        return chunks.map { chunk ->
            if (subscription) {
                encodeSubscriptionFeedback(normalizedDelegationId, chunk, speak)
            } else {
                encodeApiFeedback(normalizedDelegationId, chunk, speak)
            }
        }
    }

    /**
     * Encodes an input-audio mute/pause or unmute/resume wire command.
     */
    fun mute(muted: Boolean): String {
        val type = if (subscription) {
            if (muted) CMD_SUB_AUDIO_PAUSE else CMD_SUB_AUDIO_RESUME
        } else {
            if (muted) CMD_API_AUDIO_MUTE else CMD_API_AUDIO_UNMUTE
        }
        return JSONObject()
            .put("type", type)
            .put("event_id", nextEventId())
            .toString()
    }

    /**
     * Encodes a graceful `session.close` wire command.
     */
    fun close(): String {
        return JSONObject()
            .put("type", CMD_SESSION_CLOSE)
            .put("event_id", nextEventId())
            .toString()
    }

    private fun parseSubscriptionEvent(type: String, json: JSONObject): LiveEvent? {
        return when (type) {
            EVENT_SUB_INPUT_TRANSCRIPT -> parseSubscriptionTranscript(json, user = true)
            EVENT_SUB_OUTPUT_TRANSCRIPT -> parseSubscriptionTranscript(json, user = false)
            EVENT_SUB_DELEGATION_CREATED -> parseSubscriptionDelegation(json)
            "turn.done" -> {
                val turn = json.optJSONObject("turn") ?: return null
                if (turn.stringOrNull("role") != "user" || turn.optLong("end_ms", -1L) < 0) return null
                val id = turn.stringOrNull("id")?.takeIf(String::isNotBlank) ?: return null
                val text = turn.stringOrNull("transcript")?.trim()?.takeIf(String::isNotBlank) ?: return null
                LiveEvent.UserTurn(id, text)
            }
            else -> null
        }
    }

    private fun parseApiEvent(type: String, json: JSONObject): LiveEvent? {
        return when (type) {
            EVENT_API_INPUT_TRANSCRIPT -> parseApiTranscript(json, user = true)
            EVENT_API_OUTPUT_TRANSCRIPT -> parseApiTranscript(json, user = false)
            EVENT_API_DELEGATION_CREATED -> parseApiDelegation(json)
            else -> null
        }
    }

    private fun parseSubscriptionTranscript(json: JSONObject, user: Boolean): LiveEvent.Transcript? {
        val delta = json.optJSONObject("item")?.stringOrNull("text") ?: return null
        if (delta.isEmpty()) return null
        return LiveEvent.Transcript(user = user, delta = delta)
    }

    private fun parseApiTranscript(json: JSONObject, user: Boolean): LiveEvent.Transcript? {
        val delta = json.stringOrNull("delta") ?: return null
        if (delta.isEmpty()) return null
        return LiveEvent.Transcript(user = user, delta = delta)
    }

    private fun parseSubscriptionDelegation(json: JSONObject): LiveEvent.Delegate? {
        val item = json.optJSONObject("item") ?: return null
        if (item.stringOrNull("type") != DELEGATION_TYPE) return null
        if (item.stringOrNull("target") != CLIENT_TARGET) return null
        val id = item.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return null
        if (!rememberUnique(seenDelegationIds, id, MAX_SEEN_DELEGATION_IDS)) return null
        return LiveEvent.Delegate(id, item.stringOrNull("user_bidi_turn_id")?.takeIf(String::isNotBlank))
    }

    private fun parseApiDelegation(json: JSONObject): LiveEvent.Delegate? {
        val delegation = json.optJSONObject("delegation") ?: return null
        if (delegation.has("type") && delegation.stringOrNull("type") != DELEGATION_TYPE) {
            return null
        }
        if (delegation.stringOrNull("target") != CLIENT_TARGET) return null
        val id = delegation.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return null
        if (!rememberUnique(seenDelegationIds, id, MAX_SEEN_DELEGATION_IDS)) return null
        return LiveEvent.Delegate(id)
    }

    private fun encodeSubscriptionFeedback(
        delegationId: String?,
        chunk: String,
        speak: Boolean,
    ): String {
        val payload = JSONObject()
        if (delegationId != null) {
            payload.put("type", CMD_SUB_DELEGATION_CONTEXT_APPEND)
            payload.put("delegation_item_id", delegationId)
        } else {
            payload.put("type", CMD_SUB_SESSION_CONTEXT_APPEND)
        }
        payload.put("event_id", nextEventId())
        payload.put("channel", if (speak) CHANNEL_SPEAKABLE else CHANNEL_COMMENTARY)
        payload.put(
            "content",
            JSONArray().put(
                JSONObject()
                    .put("type", CONTENT_TYPE_INPUT_TEXT)
                    .put("text", chunk),
            ),
        )
        return payload.toString()
    }

    private fun encodeApiFeedback(
        delegationId: String?,
        chunk: String,
        speak: Boolean,
    ): String {
        return JSONObject()
            .put("type", if (speak) CMD_API_COMMENTARY_APPEND else CMD_API_THINKING_APPEND)
            .put("event_id", nextEventId())
            .put("delegation_id", delegationId ?: JSONObject.NULL)
            .put("content", chunk)
            .toString()
    }

    private fun nextEventId(): String = "$eventIdPrefix${eventSequence.incrementAndGet()}"

    private fun extractErrorCode(json: JSONObject): String {
        val errorObj = json.optJSONObject("error")
        val candidates = listOf(
            errorObj?.stringOrNull("code"),
            json.stringOrNull("code"),
            errorObj?.stringOrNull("type"),
        )
        for (candidate in candidates) {
            val sanitized = sanitizeErrorCode(candidate)
            if (sanitized != null) return sanitized
        }
        return UNKNOWN_ERROR_CODE
    }

    private fun sanitizeErrorCode(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = buildString(raw.length.coerceAtMost(MAX_ERROR_CODE_LENGTH)) {
            var index = 0
            while (index < raw.length && length < MAX_ERROR_CODE_LENGTH) {
                val cp = raw.codePointAt(index)
                val charCount = Character.charCount(cp)
                if (!Character.isISOControl(cp)) {
                    if (length + charCount > MAX_ERROR_CODE_LENGTH) break
                    appendCodePoint(cp)
                }
                index += charCount
            }
        }.trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun rememberUnique(set: LinkedHashSet<String>, id: String, maxSize: Int): Boolean {
        if (!set.add(id)) return false
        if (set.size > maxSize) {
            val oldest = set.iterator().next()
            set.remove(oldest)
        }
        return true
    }

    /**
     * Reads a JSON string property safely across both Android's `org.json` and JVM `org.json`.
     *
     * Avoids Android `JSONObject.optString` coercing explicit `JSONObject.NULL` to `"null"`
     * or converting non-string values to strings.
     */
    private fun JSONObject.stringOrNull(key: String): String? {
        if (isNull(key)) return null
        return opt(key) as? String
    }

    private fun JSONObject.finiteNonNegative(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val n = opt(key) as? Number ?: return null
        val d = n.toDouble()
        return d.takeIf { it.isFinite() && it >= 0.0 }
    }

    companion object {
        const val MAX_FEEDBACK_CHUNK_BYTES: Int = 500

        private const val WHITESPACE_LOOKBACK_BYTES: Int = 128
        private const val MAX_SEEN_EVENT_IDS: Int = 4_096
        private const val MAX_SEEN_DELEGATION_IDS: Int = 2_048
        private const val MAX_ERROR_CODE_LENGTH: Int = 128

        private const val EVENT_SESSION_STARTED = "session.started"
        private val LIVE_MODEL = Regex("""gpt-live-\d{1,2}(?:\.\d{1,2})?(?:-codex|-quip)?(?:-\d{4}-\d{2}-\d{2})?""")
        private const val EVENT_SESSION_CLOSED = "session.closed"
        private const val EVENT_SESSION_USAGE = "session.usage.updated"
        private const val EVENT_SESSION_PAUSED = "session.paused"
        private const val EVENT_SESSION_RESUMED = "session.resumed"
        private const val EVENT_ERROR = "error"

        private const val EVENT_SUB_INPUT_TRANSCRIPT = "input_transcript.added"
        private const val EVENT_SUB_OUTPUT_TRANSCRIPT = "output_transcript.added"
        private const val EVENT_SUB_DELEGATION_CREATED = "delegation.created"

        private const val EVENT_API_INPUT_TRANSCRIPT = "session.input_transcript.delta"
        private const val EVENT_API_OUTPUT_TRANSCRIPT = "session.output_transcript.delta"
        private const val EVENT_API_DELEGATION_CREATED = "session.delegation.created"

        private const val CMD_SESSION_CLOSE = "session.close"
        private const val CMD_SUB_AUDIO_PAUSE = "input_audio.pause"
        private const val CMD_SUB_AUDIO_RESUME = "input_audio.resume"
        private const val CMD_SUB_SESSION_CONTEXT_APPEND = "session.context.append"
        private const val CMD_SUB_DELEGATION_CONTEXT_APPEND = "delegation.context.append"
        private const val CMD_API_AUDIO_MUTE = "session.input_audio.mute"
        private const val CMD_API_AUDIO_UNMUTE = "session.input_audio.unmute"
        private const val CMD_API_THINKING_APPEND = "session.thinking.append"
        private const val CMD_API_COMMENTARY_APPEND = "session.commentary.append"

        private const val DELEGATION_TYPE = "delegation"
        private const val CLIENT_TARGET = "client"
        private const val CHANNEL_SPEAKABLE = "speakable"
        private const val CHANNEL_COMMENTARY = "commentary"
        private const val CONTENT_TYPE_INPUT_TEXT = "input_text"
        private const val UNKNOWN_ERROR_CODE = "unknown_error"

        /**
         * Splits [text] into non-empty chunks whose UTF-8 byte length never exceeds [maxBytes],
         * strictly respecting Unicode code point boundaries (never splitting surrogate pairs)
         * and preserving exact concatenation (`chunks.joinToString("") == text`).
         *
         * When a split is needed, prefers breaking right after a whitespace code point within
         * the trailing lookback window so spoken chunks avoid mid-word cuts when possible.
         */
        internal fun chunkUtf8(
            text: String,
            maxBytes: Int = MAX_FEEDBACK_CHUNK_BYTES,
        ): List<String> {
            require(maxBytes >= 4) { "maxBytes must fit at least one UTF-8 code point" }
            if (text.isEmpty()) return emptyList()

            val chunks = ArrayList<String>()
            val minPreferredBreakBytes = (maxBytes - WHITESPACE_LOOKBACK_BYTES).coerceAtLeast(1)

            var chunkStart = 0
            var chunkBytes = 0
            var lastBreakIndex = -1
            var lastBreakBytes = 0
            var index = 0
            val length = text.length

            while (index < length) {
                val cp = text.codePointAt(index)
                val charCount = Character.charCount(cp)
                val cpBytes = utf8ByteLength(cp)

                if (chunkBytes + cpBytes > maxBytes && index > chunkStart) {
                    if (lastBreakIndex > chunkStart && lastBreakBytes >= minPreferredBreakBytes) {
                        chunks.add(text.substring(chunkStart, lastBreakIndex))
                        chunkStart = lastBreakIndex
                        index = lastBreakIndex
                        chunkBytes = 0
                        lastBreakIndex = -1
                        lastBreakBytes = 0
                        continue
                    } else {
                        chunks.add(text.substring(chunkStart, index))
                        chunkStart = index
                        chunkBytes = 0
                        lastBreakIndex = -1
                        lastBreakBytes = 0
                    }
                }

                chunkBytes += cpBytes
                index += charCount
                if (isUnicodeWhitespace(cp)) {
                    lastBreakIndex = index
                    lastBreakBytes = chunkBytes
                }
            }

            if (chunkStart < length) {
                chunks.add(text.substring(chunkStart, length))
            }
            return chunks
        }

        private fun utf8ByteLength(codePoint: Int): Int = when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
    }
}

/**
 * Volatile, bounded in-memory transcript aggregator for live voice sessions.
 *
 * Design and behavior assumptions:
 * - No permanent storage: all state lives in bounded in-memory buffers that vanish with the
 *   instance.
 * - Consecutive deltas from the same speaker are concatenated verbatim so leading-space word
 *   tokens (`" world"`), BPE subwords (`"Kon"`, `"fig"`, `"uration"`), punctuation, and
 *   multi-unit Unicode code points reassemble without artificial spacing.
 * - When an intervening non-blank assistant utterance separates two unconsumed user utterances
 *   that share no boundary whitespace (and the next delta does not start with attaching
 *   punctuation), a single space separates them in [takeRequest] so distinct utterances never
 *   fuse into one word.
 * - [takeRequest] extracts and consumes only new user words appended since the previous
 *   [takeRequest] call (returning `null` when empty/blank or called repeatedly without new
 *   user speech), guarding against duplicate request dispatch.
 * - [context] formats recent turns with simple `"User: "` / `"Assistant: "` tags separated by
 *   newlines, bounded to at most [MAX_CONTEXT_CHARS] (1400) UTF-16 characters while never
 *   splitting UTF-16 surrogate pairs.
 * - Thread-safe for concurrent data-channel transcript arrivals and parent dispatch reads.
 */
class TranscriptWindow {

    private data class Turn(
        val user: Boolean,
        val text: StringBuilder,
    )

    private val lock = Any()
    private val turns = ArrayDeque<Turn>()
    private var totalTurnChars = 0
    private val undispatched = ArrayDeque<Turn>()
    private var totalUndispatchedChars = 0

    private val pendingUserRequest = StringBuilder()
    private var assistantIntervenedSinceUserDelta = false

    fun tail(): String = synchronized(lock) {
        turns.lastOrNull { it.user }?.text?.takeIf { it.length <= 95 }?.toString().orEmpty()
    }

    /**
     * Appends a transcript fragment for the user (`user = true`) or assistant (`user = false`).
     */
    fun append(user: Boolean, delta: String) {
        if (delta.isEmpty()) return

        synchronized(lock) {
            appendToDialogueLocked(user, delta)
            appendToUndispatchedLocked(user, delta)
            appendToPendingRequestLocked(user, delta)
        }
    }

    /**
     * Extracts and consumes only new user words since the previous [takeRequest] call.
     *
     * Returns `null` when no new non-whitespace user text has arrived since the last request.
     */
    fun takeRequest(): String? = synchronized(lock) {
        if (pendingUserRequest.isEmpty()) {
            assistantIntervenedSinceUserDelta = false
            return null
        }

        val normalized = normalizeWhitespace(pendingUserRequest)
        pendingUserRequest.setLength(0)
        assistantIntervenedSinceUserDelta = false
        normalized.takeIf { it.isNotEmpty() }
    }

    fun markDispatched() = synchronized(lock) {
        undispatched.clear()
        totalUndispatchedChars = 0
    }

    fun hasAssistantSinceDispatch(): Boolean = synchronized(lock) {
        undispatched.any { !it.user && hasVisibleContent(it.text) }
    }

    fun localContext(excludeTrailingUserText: String? = null): String = synchronized(lock) {
        if (undispatched.isEmpty()) return ""
        val excluded = excludeTrailingUserText?.let { normalizeWhitespace(it) }?.takeIf { it.isNotEmpty() }
        val limit = if (excluded != null && undispatched.last().user &&
            normalizeWhitespace(undispatched.last().text) == excluded) {
            undispatched.size - 1
        } else {
            undispatched.size
        }
        formatTurnsLocked(undispatched, limit)
    }

    /**
     * Returns a recent dialogue excerpt with simple `"User: "` / `"Assistant: "` speaker tags,
     * bounded to at most [MAX_CONTEXT_CHARS] (1400) characters and safe across Unicode code points.
     */
    fun context(): String = synchronized(lock) {
        formatTurnsLocked(turns, turns.size)
    }

    private fun formatTurnsLocked(source: ArrayDeque<Turn>, count: Int): String {
        if (count <= 0 || source.isEmpty()) return ""

        val selectedReversed = ArrayList<String>()
        var usedChars = 0

        for (i in count - 1 downTo 0) {
            val turn = source[i]
            val cleaned = normalizeWhitespace(turn.text)
            if (cleaned.isEmpty()) continue

            val prefix = if (turn.user) USER_PREFIX else ASSISTANT_PREFIX
            val fullLine = prefix + cleaned
            val separatorCost = if (selectedReversed.isEmpty()) 0 else 1
            val remaining = MAX_CONTEXT_CHARS - usedChars - separatorCost
            if (remaining <= 0) break

            if (fullLine.length <= remaining) {
                selectedReversed.add(fullLine)
                usedChars += separatorCost + fullLine.length
            } else {
                val maxTailChars = remaining - prefix.length - ELLIPSIS.length
                val canIncludeClipped =
                    selectedReversed.isEmpty() || maxTailChars >= MIN_CLIPPED_TURN_CHARS
                if (canIncludeClipped && maxTailChars > 0) {
                    val tail = codePointSafeSuffix(cleaned, maxTailChars)
                    if (tail.isNotEmpty()) {
                        selectedReversed.add(prefix + ELLIPSIS + tail)
                    }
                }
                break
            }
        }

        if (selectedReversed.isEmpty()) return ""
        selectedReversed.reverse()
        return selectedReversed.joinToString("\n")
    }

    private fun appendToUndispatchedLocked(user: Boolean, delta: String) {
        val last = undispatched.lastOrNull()
        if (last != null && last.user == user) {
            last.text.append(delta)
            totalUndispatchedChars += delta.length
        } else {
            if (!hasVisibleContent(delta)) return
            undispatched.addLast(Turn(user = user, text = StringBuilder(delta)))
            totalUndispatchedChars += delta.length
        }

        while (
            undispatched.size > 1 &&
            totalUndispatchedChars > MAX_CONTEXT_CHARS &&
            totalUndispatchedChars - undispatched.first().text.length >= MAX_CONTEXT_CHARS
        ) {
            val removed = undispatched.removeFirst()
            totalUndispatchedChars -= removed.text.length
        }
        val oldest = undispatched.firstOrNull()
        if (oldest != null && totalUndispatchedChars > MAX_CONTEXT_CHARS) {
            val excess = totalUndispatchedChars - MAX_CONTEXT_CHARS
            val targetOldestLen = (oldest.text.length - excess).coerceAtLeast(0)
            val before = oldest.text.length
            trimFrontCodePointSafe(oldest.text, targetOldestLen)
            totalUndispatchedChars -= (before - oldest.text.length)
            if (oldest.text.isEmpty() && undispatched.size > 1) {
                undispatched.removeFirst()
            }
        }
    }

    private fun appendToDialogueLocked(user: Boolean, delta: String) {
        val last = turns.lastOrNull()
        if (last != null && last.user == user) {
            last.text.append(delta)
            totalTurnChars += delta.length
        } else {
            if (!hasVisibleContent(delta)) return
            turns.addLast(Turn(user = user, text = StringBuilder(delta)))
            totalTurnChars += delta.length
        }

        pruneDialogueLocked()
    }

    private fun pruneDialogueLocked() {
        while (
            turns.size > 1 &&
            totalTurnChars > MAX_RETAINED_DIALOGUE_CHARS &&
            totalTurnChars - turns.first().text.length >= MAX_CONTEXT_CHARS
        ) {
            val removed = turns.removeFirst()
            totalTurnChars -= removed.text.length
        }
        val oldest = turns.firstOrNull()
        if (oldest != null && totalTurnChars > MAX_RETAINED_DIALOGUE_CHARS) {
            val excess = totalTurnChars - MAX_RETAINED_DIALOGUE_CHARS
            val targetOldestLen = (oldest.text.length - excess).coerceAtLeast(0)
            val before = oldest.text.length
            trimFrontCodePointSafe(oldest.text, targetOldestLen)
            totalTurnChars -= (before - oldest.text.length)
            if (oldest.text.isEmpty() && turns.size > 1) {
                turns.removeFirst()
            }
        }
    }

    private fun appendToPendingRequestLocked(user: Boolean, delta: String) {
        val visible = hasVisibleContent(delta)
        if (!user) {
            if (visible && pendingUserRequest.isNotEmpty()) {
                assistantIntervenedSinceUserDelta = true
            }
            return
        }

        if (pendingUserRequest.isEmpty()) {
            if (!visible) return
            pendingUserRequest.append(delta)
            assistantIntervenedSinceUserDelta = false
        } else {
            if (assistantIntervenedSinceUserDelta && visible) {
                if (!endsWithWhitespace(pendingUserRequest) && !startsWithNoSpaceBoundary(delta)) {
                    pendingUserRequest.append(' ')
                }
                assistantIntervenedSinceUserDelta = false
            }
            pendingUserRequest.append(delta)
        }

        if (pendingUserRequest.length > MAX_PENDING_REQUEST_CHARS) {
            trimFrontCodePointSafe(pendingUserRequest, MAX_PENDING_REQUEST_CHARS)
        }
    }

    private fun endsWithWhitespace(cs: CharSequence): Boolean {
        if (cs.isEmpty()) return false
        val cp = Character.codePointBefore(cs, cs.length)
        return isUnicodeWhitespace(cp)
    }

    private fun startsWithNoSpaceBoundary(text: String): Boolean {
        if (text.isEmpty()) return true
        val cp = text.codePointAt(0)
        if (isUnicodeWhitespace(cp)) return true
        return cp in ATTACHING_PUNCTUATION_CODE_POINTS
    }

    private fun normalizeWhitespace(cs: CharSequence): String {
        val result = StringBuilder(cs.length)
        var pendingSpace = false
        var index = 0
        val length = cs.length

        while (index < length) {
            val cp = Character.codePointAt(cs, index)
            val charCount = Character.charCount(cp)
            when {
                isUnicodeWhitespace(cp) -> {
                    if (result.isNotEmpty()) {
                        pendingSpace = true
                    }
                }
                Character.isISOControl(cp) -> {
                    // Drop non-whitespace control characters.
                }
                else -> {
                    if (pendingSpace) {
                        result.append(' ')
                        pendingSpace = false
                    }
                    result.appendCodePoint(cp)
                }
            }
            index += charCount
        }
        return result.toString()
    }

    private fun codePointSafeSuffix(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text

        var start = text.length - maxChars
        if (start < text.length && Character.isLowSurrogate(text[start])) {
            start++
        }

        // Prefer starting at a clean word boundary shortly after the cut when enough text remains.
        if (start > 0 && start < text.length) {
            val prevCp = text.codePointBefore(start)
            if (!isUnicodeWhitespace(prevCp)) {
                val maxSkip = ((text.length - start) / 4).coerceAtMost(WORD_BOUNDARY_LOOKAHEAD_CHARS)
                var scan = start
                val scanLimit = (start + maxSkip).coerceAtMost(text.length)
                while (scan < scanLimit) {
                    val cp = text.codePointAt(scan)
                    val charCount = Character.charCount(cp)
                    if (isUnicodeWhitespace(cp)) {
                        start = scan + charCount
                        break
                    }
                    scan += charCount
                }
            }
        }

        while (start < text.length) {
            val cp = text.codePointAt(start)
            if (!isUnicodeWhitespace(cp)) break
            start += Character.charCount(cp)
        }
        return if (start < text.length) text.substring(start) else ""
    }

    private fun trimFrontCodePointSafe(sb: StringBuilder, maxChars: Int) {
        if (sb.length <= maxChars) return
        var drop = sb.length - maxChars
        if (drop < sb.length && Character.isLowSurrogate(sb[drop])) {
            drop++
        }
        sb.delete(0, drop)
    }

    companion object {
        const val MAX_CONTEXT_CHARS: Int = 1_400

        private const val MAX_RETAINED_DIALOGUE_CHARS: Int = 4_096
        private const val MAX_PENDING_REQUEST_CHARS: Int = 8_192
        private const val MIN_CLIPPED_TURN_CHARS: Int = 24
        private const val WORD_BOUNDARY_LOOKAHEAD_CHARS: Int = 32

        private const val USER_PREFIX = "User: "
        private const val ASSISTANT_PREFIX = "Assistant: "
        private const val ELLIPSIS = "…"

        private val ATTACHING_PUNCTUATION_CODE_POINTS = setOf(
            '.'.code,
            ','.code,
            '!'.code,
            '?'.code,
            ';'.code,
            ':'.code,
            ')'.code,
            ']'.code,
            '}'.code,
            '\''.code,
            '’'.code,
        )
    }
}

private fun isUnicodeWhitespace(codePoint: Int): Boolean {
    return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)
}

private fun hasVisibleContent(text: CharSequence): Boolean {
    var index = 0
    while (index < text.length) {
        val cp = Character.codePointAt(text, index)
        if (!isUnicodeWhitespace(cp) && !Character.isISOControl(cp)) {
            return true
        }
        index += Character.charCount(cp)
    }
    return false
}
