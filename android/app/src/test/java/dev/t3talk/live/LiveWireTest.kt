package dev.t3talk.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveWireTest {
    @Test fun startupReportsOnlyValidatedModelAndTiming() {
        val wire = LiveWire(subscription = false)
        assertEquals(LiveEvent.Started("gpt-live-1.2-2026-12-18", "low"),
            wire.accept("""{"type":"session.started","session":{"model":"gpt-live-1.2-2026-12-18","speech_eagerness":"low"}}"""))
        assertEquals(LiveEvent.Started(),
            wire.accept("""{"type":"session.started","session":{"model":"gpt-live-1.2 private fields","speech_eagerness":"typo"}}"""))
    }


    // -------------------------------------------------------------------------
    // Common lifecycle, error handling, and robustness
    // -------------------------------------------------------------------------

    @Test
    fun parsesCommonLifecycleEventsInBothModes() {
        for (subscription in listOf(false, true)) {
            val wire = LiveWire(subscription = subscription)

            assertEquals(
                LiveEvent.Started(sessionId = "live_1"),
                wire.accept("""{"type":"session.started","event_id":"evt_start","session":{"id":"live_1"}}"""),
            )
            assertEquals(
                LiveEvent.Closed(reason = "close_requested"),
                wire.accept("""{"type":"session.closed","event_id":"evt_close","reason":"close_requested"}"""),
            )
        }
    }

    @Test
    fun parsesUsageStandbyAndClosedMetrics() {
        val api = LiveWire(subscription = false)
        assertEquals(
            LiveEvent.Usage(seconds = 15.0, activeSeconds = 15.0, pausedSeconds = 0.0, contextRatio = 0.0275),
            api.accept("""{"type":"session.usage.updated","event_id":"u1","usage":{"seconds":15,"active_seconds":15,"paused_seconds":0},"context_window":{"usage_ratio":0.0275}}"""),
        )
        assertEquals(LiveEvent.Standby(paused = true), api.accept("""{"type":"session.paused","event_id":"p1"}"""))
        assertEquals(LiveEvent.Standby(paused = false), api.accept("""{"type":"session.resumed","event_id":"r1"}"""))
        assertEquals(
            LiveEvent.Closed(reason = "close_requested", usageSeconds = 28.0, activeSeconds = 20.0, pausedSeconds = 8.0),
            api.accept("""{"type":"session.closed","event_id":"c1","reason":"close_requested","usage":{"seconds":28,"active_seconds":20,"paused_seconds":8}}"""),
        )
    }

    @Test
    fun parsesErrorCodesSafelyWithoutExposingMessages() {
        val api = LiveWire(subscription = false)
        assertEquals(
            LiveEvent.Failed("unknown_parameter"),
            api.accept(
                """
                {
                  "type": "error",
                  "event_id": "e1",
                  "error": {
                    "type": "invalid_request_error",
                    "code": "unknown_parameter",
                    "message": "Secret token sk-live-secret rejected"
                  }
                }
                """.trimIndent(),
            ),
        )

        // When error.code is null, fall back to error.type (documented OpenAI GPT-Live behavior).
        assertEquals(
            LiveEvent.Failed("server_error"),
            api.accept(
                """
                {
                  "type": "error",
                  "event_id": "e2",
                  "error": {
                    "type": "server_error",
                    "code": null,
                    "message": "Bearer sensitive-value"
                  }
                }
                """.trimIndent(),
            ),
        )

        // Top-level code fallback.
        val sub = LiveWire(subscription = true)
        assertEquals(
            LiveEvent.Failed("session_expired"),
            sub.accept("""{"type":"error","code":"session_expired","message":"do not surface"}"""),
        )

        // Never leak free-form error.message when code and type are absent.
        assertEquals(
            LiveEvent.Failed("unknown_error"),
            sub.accept("""{"type":"error","error":{"message":"Authorization: Bearer secret123"}}"""),
        )

        // Strip control characters from error code.
        assertEquals(
            LiveEvent.Failed("rate_limit_exceeded"),
            sub.accept("""{"type":"error","error":{"code":" rate_limit_exceeded\r\n\t "}}"""),
        )
    }

    @Test
    fun ignoresMalformedNonObjectAndUnknownEvents() {
        for (subscription in listOf(false, true)) {
            val wire = LiveWire(subscription = subscription)

            assertNull(wire.accept(""))
            assertNull(wire.accept("   "))
            assertNull(wire.accept("not json at all"))
            assertNull(wire.accept("{broken"))
            assertNull(wire.accept("""["array"]"""))
            assertNull(wire.accept(""""just a string""""))
            assertNull(wire.accept("42"))
            assertNull(wire.accept("""{}"""))
            assertNull(wire.accept("""{"type":null}"""))
            assertNull(wire.accept("""{"type":""}"""))
            assertNull(wire.accept("""{"type":123}"""))
            assertNull(wire.accept("""{"type":"session.updated","session":{"id":"live_1"}}"""))
            assertNull(wire.accept("""{"type":"session.commentary.appended","client_event_id":"c1"}"""))
            assertNull(wire.accept("""{"type":"session.input_audio.muted"}"""))
            assertNull(wire.accept("""{"type":"output_audio.delta","audio":"AAE="}"""))
            assertNull(wire.accept("""{"type":"turn.done","turn":{"id":"t1","role":"user","transcript":"hello"}}"""))
            assertNull(wire.accept("""{"type":"response.event","delegation_id":"d1","event":{"type":"response.output_text.delta"}}"""))
        }
    }

    // -------------------------------------------------------------------------
    // OpenAI API GPT-Live inbound parsing
    // -------------------------------------------------------------------------

    @Test
    fun parsesApiTranscriptsAndDelegationsAndIgnoresSubscriptionFrames() {
        val wire = LiveWire(subscription = false)

        assertEquals(
            LiveEvent.Transcript(user = true, delta = "Check"),
            wire.accept("""{"type":"session.input_transcript.delta","event_id":"t1","delta":"Check","start_ms":0,"end_ms":200}"""),
        )
        assertEquals(
            LiveEvent.Transcript(user = true, delta = " "),
            wire.accept("""{"type":"session.input_transcript.delta","event_id":"t2","delta":" ","start_ms":200,"end_ms":250}"""),
        )
        assertEquals(
            LiveEvent.Transcript(user = false, delta = " Sure!"),
            wire.accept("""{"type":"session.output_transcript.delta","event_id":"t3","delta":" Sure!","start_ms":300,"end_ms":500}"""),
        )

        // Empty or null transcript deltas are ignored.
        assertNull(wire.accept("""{"type":"session.input_transcript.delta","delta":""}"""))
        assertNull(wire.accept("""{"type":"session.output_transcript.delta","delta":null}"""))
        assertNull(wire.accept("""{"type":"session.input_transcript.delta","delta":123}"""))

        // Client delegation accepted (both with explicit type and omitted default type).
        assertEquals(
            LiveEvent.Delegate("del_abc123"),
            wire.accept(
                """
                {
                  "type": "session.delegation.created",
                  "event_id": "d1",
                  "offset_ms": 1200,
                  "delegation": {"id": "del_abc123", "type": "delegation", "target": "client"}
                }
                """.trimIndent(),
            ),
        )
        assertEquals(
            LiveEvent.Delegate("del_minimal"),
            wire.accept(
                """
                {
                  "type": "session.delegation.created",
                  "event_id": "d2",
                  "delegation": {"id": "del_minimal", "target": "client"}
                }
                """.trimIndent(),
            ),
        )

        // Non-client targets, wrong types, and blank/invalid IDs must be ignored.
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":"del_resp","type":"delegation","target":"responses"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":"del_dec","type":"delegation","target":"decisions"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":"del_unk","type":"delegation","target":"server"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":"del_notarget","type":"delegation"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":"del_badtype","type":"message","target":"client"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":"del_nulltype","type":null,"target":"client"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":"   ","type":"delegation","target":"client"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":null,"type":"delegation","target":"client"}}"""),
        )
        assertNull(
            wire.accept("""{"type":"session.delegation.created","delegation":{"id":99,"type":"delegation","target":"client"}}"""),
        )

        // Subscription-only events are ignored in API mode.
        assertNull(wire.accept("""{"type":"input_transcript.added","item":{"text":"ignored"}}"""))
        assertNull(wire.accept("""{"type":"output_transcript.added","item":{"text":"ignored"}}"""))
        assertNull(wire.accept("""{"type":"delegation.created","item":{"id":"sub_1","type":"delegation","target":"client"}}"""))
    }

    // -------------------------------------------------------------------------
    // ChatGPT Codex frameless bidi inbound parsing
    // -------------------------------------------------------------------------

    @Test
    fun parsesSubscriptionTranscriptsAndDelegationsAndIgnoresApiFrames() {
        val wire = LiveWire(subscription = true)

        assertEquals(
            LiveEvent.Transcript(user = true, delta = "Hallo"),
            wire.accept("""{"type":"input_transcript.added","item":{"id":"in_1","type":"input_transcript","text":"Hallo"}}"""),
        )
        assertEquals(
            LiveEvent.Transcript(user = false, delta = " Wie geht's?"),
            wire.accept("""{"type":"output_transcript.added","item":{"id":"out_1","type":"output_transcript","text":" Wie geht's?"}}"""),
        )
        assertNull(wire.accept("""{"type":"input_transcript.added","item":{"text":""}}"""))
        assertNull(wire.accept("""{"type":"input_transcript.added","item":{"text":null}}"""))
        assertNull(wire.accept("""{"type":"output_transcript.added"}"""))

        // Valid frameless delegation with and without content array.
        assertEquals(
            LiveEvent.Delegate("handoff-123"),
            wire.accept(
                """
                {
                  "type": "delegation.created",
                  "offset_ms": 1000,
                  "item": {
                    "id": "handoff-123",
                    "type": "delegation",
                    "target": "client",
                    "content": [{"type": "input_text", "text": "check the weather"}]
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals(
            LiveEvent.Delegate("handoff-456"),
            wire.accept(
                """{"type":"delegation.created","item":{"id":"handoff-456","type":"delegation","target":"client"}}""",
            ),
        )

        // Subscription delegation strictly requires item.type == "delegation", target == "client", non-blank id.
        assertNull(wire.accept("""{"type":"delegation.created","item":{"id":"x1","target":"client"}}"""))
        assertNull(wire.accept("""{"type":"delegation.created","item":{"id":"x2","type":"message","target":"client"}}"""))
        assertNull(wire.accept("""{"type":"delegation.created","item":{"id":"x3","type":"delegation","target":"responses"}}"""))
        assertNull(wire.accept("""{"type":"delegation.created","item":{"id":"x4","type":"delegation"}}"""))
        assertNull(wire.accept("""{"type":"delegation.created","item":{"id":"  ","type":"delegation","target":"client"}}"""))
        assertNull(wire.accept("""{"type":"delegation.created","item":{"id":null,"type":"delegation","target":"client"}}"""))

        // API-only events are ignored in subscription mode.
        assertNull(wire.accept("""{"type":"session.input_transcript.delta","delta":"ignored"}"""))
        assertNull(wire.accept("""{"type":"session.output_transcript.delta","delta":"ignored"}"""))
        assertNull(wire.accept("""{"type":"session.delegation.created","delegation":{"id":"api_1","type":"delegation","target":"client"}}"""))
    }

    // -------------------------------------------------------------------------
    // Deduplication
    // -------------------------------------------------------------------------

    @Test
    fun deduplicatesByEventIdAndByDelegationId() {
        val api = LiveWire(subscription = false)

        // Same event_id on transcript is dropped.
        val transcriptFrame = """{"type":"session.input_transcript.delta","event_id":"evt_dup_1","delta":"yes"}"""
        assertEquals(LiveEvent.Transcript(true, "yes"), api.accept(transcriptFrame))
        assertNull(api.accept(transcriptFrame))

        // Events without event_id are NOT dropped for repeated words.
        val noEventIdTranscript = """{"type":"session.input_transcript.delta","delta":" yes"}"""
        assertEquals(LiveEvent.Transcript(true, " yes"), api.accept(noEventIdTranscript))
        assertEquals(LiveEvent.Transcript(true, " yes"), api.accept(noEventIdTranscript))

        // Same delegation id with a DIFFERENT event_id is dropped.
        val del1 = """{"type":"session.delegation.created","event_id":"evt_d1","delegation":{"id":"del_same","type":"delegation","target":"client"}}"""
        val del1DifferentEventId = """{"type":"session.delegation.created","event_id":"evt_d2","delegation":{"id":"del_same","type":"delegation","target":"client"}}"""
        assertEquals(LiveEvent.Delegate("del_same"), api.accept(del1))
        assertNull(api.accept(del1))
        assertNull(api.accept(del1DifferentEventId))

        // Subscription mode also deduplicates delegation id even without event_id.
        val sub = LiveWire(subscription = true)
        val subDel = """{"type":"delegation.created","item":{"id":"item_same","type":"delegation","target":"client"}}"""
        assertEquals(LiveEvent.Delegate("item_same"), sub.accept(subDel))
        assertNull(sub.accept(subDel))
    }

    @Test
    fun dedupSetsStayBoundedOverLongSessions() {
        val wire = LiveWire(subscription = false)
        for (i in 1..5_000) {
            val ev = wire.accept("""{"type":"session.input_transcript.delta","event_id":"evt_$i","delta":"x"}""")
            assertEquals(LiveEvent.Transcript(true, "x"), ev)
        }
        // Recent event_id is still deduplicated.
        assertNull(wire.accept("""{"type":"session.input_transcript.delta","event_id":"evt_5000","delta":"x"}"""))
    }

    // -------------------------------------------------------------------------
    // Outbound encoding: mute, close, feedback
    // -------------------------------------------------------------------------

    @Test
    fun encodesMuteAndCloseForApiAndSubscription() {
        val api = LiveWire(subscription = false)
        val apiMute = JSONObject(api.mute(true))
        val apiUnmute = JSONObject(api.mute(false))
        val apiClose = JSONObject(api.close())

        assertEquals("session.input_audio.mute", apiMute.getString("type"))
        assertEquals("session.input_audio.unmute", apiUnmute.getString("type"))
        assertEquals("session.close", apiClose.getString("type"))
        assertUniqueNonBlankEventIds(apiMute, apiUnmute, apiClose)

        val sub = LiveWire(subscription = true)
        val subPause = JSONObject(sub.mute(true))
        val subResume = JSONObject(sub.mute(false))
        val subClose = JSONObject(sub.close())

        assertEquals("input_audio.pause", subPause.getString("type"))
        assertEquals("input_audio.resume", subResume.getString("type"))
        assertEquals("session.close", subClose.getString("type"))
        assertUniqueNonBlankEventIds(subPause, subResume, subClose)
    }

    @Test
    fun encodesApiFeedbackWithSpeakThinkingAndExplicitNullDelegationId() {
        val wire = LiveWire(subscription = false)

        assertTrue(wire.feedback("del_1", "", speak = true).isEmpty())
        assertTrue(wire.feedback("del_1", "   \n\t ", speak = false).isEmpty())

        // Spoken commentary with delegation_id
        val speakMsgs = wire.feedback("del_123", "The build succeeded.", speak = true)
        assertEquals(1, speakMsgs.size)
        val speakJson = JSONObject(speakMsgs.single())
        assertEquals("session.commentary.append", speakJson.getString("type"))
        assertEquals("del_123", speakJson.getString("delegation_id"))
        assertEquals("The build succeeded.", speakJson.getString("content"))
        assertTrue(speakJson.getString("event_id").isNotBlank())

        // Silent thinking with delegation_id
        val thinkMsgs = wire.feedback("del_123", "Running unit tests.", speak = false)
        assertEquals(1, thinkMsgs.size)
        val thinkJson = JSONObject(thinkMsgs.single())
        assertEquals("session.thinking.append", thinkJson.getString("type"))
        assertEquals("del_123", thinkJson.getString("delegation_id"))
        assertEquals("Running unit tests.", thinkJson.getString("content"))

        // Null delegation_id MUST serialize explicit `"delegation_id":null`
        val nullMsgs = wire.feedback(null, "Background task ready.", speak = true)
        assertEquals(1, nullMsgs.size)
        assertTrue(
            "Expected explicit null delegation_id in JSON: ${nullMsgs.single()}",
            nullMsgs.single().contains("\"delegation_id\":null"),
        )
        val nullJson = JSONObject(nullMsgs.single())
        assertEquals("session.commentary.append", nullJson.getString("type"))
        assertTrue(nullJson.has("delegation_id"))
        assertTrue(nullJson.isNull("delegation_id"))
        assertEquals("Background task ready.", nullJson.getString("content"))

        // Blank delegation_id normalized to explicit null
        val blankDelMsgs = wire.feedback("   ", "General note.", speak = false)
        assertEquals(1, blankDelMsgs.size)
        val blankDelJson = JSONObject(blankDelMsgs.single())
        assertEquals("session.thinking.append", blankDelJson.getString("type"))
        assertTrue(blankDelJson.has("delegation_id"))
        assertTrue(blankDelJson.isNull("delegation_id"))

        assertUniqueNonBlankEventIds(speakJson, thinkJson, nullJson, blankDelJson)
    }

    @Test
    fun encodesSubscriptionFeedbackChannelsAndContentArray() {
        val wire = LiveWire(subscription = true)

        assertTrue(wire.feedback("item_1", "   ", speak = true).isEmpty())

        // With delegation id + speak=true -> delegation.context.append, channel=speakable
        val delSpeakMsgs = wire.feedback("item_77", "Fertig!", speak = true)
        assertEquals(1, delSpeakMsgs.size)
        val delSpeakJson = JSONObject(delSpeakMsgs.single())
        assertEquals("delegation.context.append", delSpeakJson.getString("type"))
        assertEquals("item_77", delSpeakJson.getString("delegation_item_id"))
        assertEquals("speakable", delSpeakJson.getString("channel"))
        val delSpeakContent = delSpeakJson.getJSONArray("content")
        assertEquals(1, delSpeakContent.length())
        assertEquals("input_text", delSpeakContent.getJSONObject(0).getString("type"))
        assertEquals("Fertig!", delSpeakContent.getJSONObject(0).getString("text"))

        // With delegation id + speak=false -> delegation.context.append, channel=commentary
        val delThinkMsgs = wire.feedback("item_77", "Suche läuft.", speak = false)
        assertEquals(1, delThinkMsgs.size)
        val delThinkJson = JSONObject(delThinkMsgs.single())
        assertEquals("delegation.context.append", delThinkJson.getString("type"))
        assertEquals("item_77", delThinkJson.getString("delegation_item_id"))
        assertEquals("commentary", delThinkJson.getString("channel"))
        assertEquals("Suche läuft.", delThinkJson.getJSONArray("content").getJSONObject(0).getString("text"))

        // Null or blank delegation id -> session.context.append without delegation_item_id
        val sessSpeakMsgs = wire.feedback(null, "Update bereit.", speak = true)
        val sessSpeakJson = JSONObject(sessSpeakMsgs.single())
        assertEquals("session.context.append", sessSpeakJson.getString("type"))
        assertFalse(sessSpeakJson.has("delegation_item_id"))
        assertEquals("speakable", sessSpeakJson.getString("channel"))
        assertEquals("Update bereit.", sessSpeakJson.getJSONArray("content").getJSONObject(0).getString("text"))

        val sessThinkMsgs = wire.feedback("  ", "Leiser Status.", speak = false)
        val sessThinkJson = JSONObject(sessThinkMsgs.single())
        assertEquals("session.context.append", sessThinkJson.getString("type"))
        assertFalse(sessThinkJson.has("delegation_item_id"))
        assertEquals("commentary", sessThinkJson.getString("channel"))
        assertEquals("Leiser Status.", sessThinkJson.getJSONArray("content").getJSONObject(0).getString("text"))

        assertUniqueNonBlankEventIds(delSpeakJson, delThinkJson, sessSpeakJson, sessThinkJson)
    }

    @Test
    fun chunksFeedbackUtf8SafelyAtOrBelow500BytesWithUniqueEventIds() {
        val cases = listOf(
            "a".repeat(500),
            "a".repeat(501),
            "a".repeat(1_201),
            "ä".repeat(300), // 2-byte UTF-8 (600 bytes)
            "a".repeat(499) + "ä" + "z", // 2-byte boundary straddle
            "€".repeat(200), // 3-byte UTF-8 (600 bytes)
            "a".repeat(498) + "€" + "z", // 3-byte boundary straddle
            "🙂".repeat(200), // 4-byte UTF-8 surrogate pairs (800 bytes)
            "a".repeat(497) + "🙂" + "z", // 4-byte boundary straddle (497 + 4 > 500)
            "a".repeat(496) + "🙂", // exact 500-byte fit with trailing surrogate pair
            "Das ist ein längerer deutscher Satz mit Umlauten äöüß und Emojis 🚀 zum Testen der Wortgrenzen. ".repeat(12),
        )

        for (subscription in listOf(false, true)) {
            val wire = LiveWire(subscription = subscription)
            val allEventIds = HashSet<String>()

            for (text in cases) {
                val frames = wire.feedback("del_chunk", text, speak = true)
                assertTrue("Expected at least one frame", frames.isNotEmpty())

                val reconstructed = StringBuilder()
                for (frame in frames) {
                    val json = JSONObject(frame)
                    val eventId = json.getString("event_id")
                    assertTrue("event_id must be non-blank", eventId.isNotBlank())
                    assertTrue("event_id must be globally unique", allEventIds.add(eventId))

                    val chunk = if (subscription) {
                        json.getJSONArray("content").getJSONObject(0).getString("text")
                    } else {
                        json.getString("content")
                    }
                    val utf8Bytes = chunk.toByteArray(Charsets.UTF_8).size
                    assertTrue("Chunk exceeded 500 UTF-8 bytes: $utf8Bytes", utf8Bytes <= LiveWire.MAX_FEEDBACK_CHUNK_BYTES)
                    assertTrue("Chunk must not be empty", chunk.isNotEmpty())
                    assertNoUnpairedSurrogates(chunk)
                    reconstructed.append(chunk)
                }

                assertEquals(text, reconstructed.toString())
            }
        }
    }

    @Test
    fun exact500ByteInputProducesSingleChunkAnd501ProducesTwo() {
        val wire = LiveWire(subscription = true)
        assertEquals(1, wire.feedback("d1", "a".repeat(500), speak = true).size)
        assertEquals(2, wire.feedback("d1", "a".repeat(501), speak = true).size)
        assertEquals(1, wire.feedback("d1", "🙂".repeat(125), speak = true).size) // 125 * 4 = 500 bytes
        assertEquals(2, wire.feedback("d1", "🙂".repeat(126), speak = true).size) // 504 bytes
    }

    // -------------------------------------------------------------------------
    // TranscriptWindow: takeRequest() and context()
    // -------------------------------------------------------------------------

    @Test
    fun emptyWindowReturnsNullRequestAndEmptyContext() {
        val window = TranscriptWindow()
        assertNull(window.takeRequest())
        assertEquals("", window.context())
    }

    @Test
    fun takeRequestHandlesLeadingSpaceSubwordsAndUnicodeCodepoints() {
        val window = TranscriptWindow()

        // Realistic streaming mix: leading-space words, BPE subwords, punctuation, umlauts, 4-byte emojis, CJK.
        val deltas = listOf(
            "Kon",
            "fig",
            "uration",
            " für",
            " Mün",
            "chen",
            " 🚀",
            " aktual",
            "isieren",
            " (",
            "€",
            "50",
            ",",
            " 日本",
            "語",
            ")",
            "!",
        )
        for (delta in deltas) {
            window.append(user = true, delta = delta)
        }

        val request = window.takeRequest()
        assertEquals("Konfiguration für München 🚀 aktualisieren (€50, 日本語)!", request)
        assertNoUnpairedSurrogates(request!!)

        // Duplicate guard: calling takeRequest again with no new user words returns null.
        assertNull(window.takeRequest())
    }

    @Test
    fun takeRequestExtractsOnlyNewUserWordsAndGuardsDuplicates() {
        val window = TranscriptWindow()

        // Assistant speech alone produces no user request.
        window.append(user = false, delta = "Hallo, wie kann ich helfen?")
        assertNull(window.takeRequest())

        // First user request.
        window.append(user = true, delta = "  Prüfe")
        window.append(user = true, delta = " bitte")
        window.append(user = true, delta = " meine")
        window.append(user = true, delta = " Mails.")
        assertEquals("Prüfe bitte meine Mails.", window.takeRequest())
        assertNull(window.takeRequest())

        // Assistant reply and whitespace-only user fragments must not trigger another request.
        window.append(user = false, delta = "Ich schaue nach.")
        window.append(user = true, delta = "")
        window.append(user = true, delta = "   \n\t ")
        assertNull(window.takeRequest())

        // Second user request extracts ONLY the new words.
        window.append(user = true, delta = " Und")
        window.append(user = true, delta = " schau")
        window.append(user = true, delta = " in")
        window.append(user = true, delta = " den")
        window.append(user = true, delta = " Kalender")
        assertEquals("Und schau in den Kalender", window.takeRequest())
        assertNull(window.takeRequest())

        // Genuine repeated short confirmation in a subsequent turn is still accepted.
        window.append(user = false, delta = "Soll ich das senden?")
        window.append(user = true, delta = "Ja")
        assertEquals("Ja", window.takeRequest())
        window.append(user = false, delta = "Auch die zweite Nachricht?")
        window.append(user = true, delta = "Ja")
        assertEquals("Ja", window.takeRequest())
        assertNull(window.takeRequest())
    }

    @Test
    fun takeRequestPreservesRepeatedWordsAndHandlesInterleavedTurns() {
        val window = TranscriptWindow()

        // Repeated words in one utterance are kept intact.
        window.append(user = true, delta = "no")
        window.append(user = true, delta = " no")
        window.append(user = true, delta = " no")
        assertEquals("no no no", window.takeRequest())

        // Full-duplex overlap with leading space.
        window.append(user = true, delta = "I'd like")
        window.append(user = false, delta = "Sure")
        window.append(user = true, delta = " to change my booking")
        assertEquals("I'd like to change my booking", window.takeRequest())

        // Full-duplex overlap with trailing space.
        window.append(user = true, delta = "What can ")
        window.append(user = false, delta = "A bunch ")
        window.append(user = true, delta = "you do?")
        assertEquals("What can you do?", window.takeRequest())

        // Separate user utterances split by an assistant turn without boundary spaces don't fuse.
        window.append(user = true, delta = "Hallo")
        window.append(user = false, delta = "Hey, was gibt's?")
        window.append(user = true, delta = "Öffne mein Projekt")
        assertEquals("Hallo Öffne mein Projekt", window.takeRequest())

        // Attaching punctuation after assistant backchannel does not get an unwanted space.
        window.append(user = true, delta = "Check mail")
        window.append(user = false, delta = "Mm-hmm")
        window.append(user = true, delta = "?")
        assertEquals("Check mail?", window.takeRequest())

        // Blank assistant delta does not split user subwords.
        window.append(user = true, delta = "Kon")
        window.append(user = false, delta = "   ")
        window.append(user = true, delta = "figuration")
        assertEquals("Konfiguration", window.takeRequest())
    }

    @Test
    fun contextFormatsSpeakerTagsAndBoundsDialogueTo1400Chars() {
        val window = TranscriptWindow()
        window.append(user = true, delta = "Hey")
        window.append(user = true, delta = " check")
        window.append(user = true, delta = " weather")
        window.append(user = false, delta = "Checking")
        window.append(user = false, delta = " Berlin now.")
        window.append(user = true, delta = " Make it tomorrow.")

        assertEquals(
            "User: Hey check weather\nAssistant: Checking Berlin now.\nUser: Make it tomorrow.",
            window.context(),
        )

        // Feed many turns well past 1400 chars; context must stay bounded and keep newest turns.
        for (i in 1..80) {
            window.append(user = true, delta = "User question number $i about project status and details.")
            window.append(user = false, delta = "Assistant answer number $i confirming latest update.")
        }

        val ctx = window.context()
        assertTrue("context exceeded 1400 chars: ${ctx.length}", ctx.length <= TranscriptWindow.MAX_CONTEXT_CHARS)
        assertTrue("Expected most recent assistant turn in context", ctx.contains("Assistant answer number 80"))
        assertTrue("Expected most recent user turn in context", ctx.contains("User question number 80"))
        assertFalse("Oldest turn should have been dropped", ctx.contains("User question number 1 "))
        assertNoUnpairedSurrogates(ctx)
    }

    @Test
    fun contextTruncatesSingleHugeTurnAndSurrogatePairsSafely() {
        val emojiWindow = TranscriptWindow()
        emojiWindow.append(user = true, delta = "a" + "🚀".repeat(1_000))

        val emojiCtx = emojiWindow.context()
        assertTrue("context exceeded 1400 chars: ${emojiCtx.length}", emojiCtx.length <= TranscriptWindow.MAX_CONTEXT_CHARS)
        assertTrue(emojiCtx.startsWith("User: …"))
        assertNoUnpairedSurrogates(emojiCtx)

        // Huge user turn (> internal retention cap) followed by short assistant reply preserves both.
        val mixedWindow = TranscriptWindow()
        mixedWindow.append(user = true, delta = "Start " + "word ".repeat(1_200) + "FINAL_TOKEN")
        mixedWindow.append(user = false, delta = "Got it!")

        val mixedCtx = mixedWindow.context()
        assertTrue("context exceeded 1400 chars: ${mixedCtx.length}", mixedCtx.length <= TranscriptWindow.MAX_CONTEXT_CHARS)
        assertTrue(mixedCtx.contains("FINAL_TOKEN"))
        assertTrue(mixedCtx.endsWith("Assistant: Got it!"))
        assertNoUnpairedSurrogates(mixedCtx)
    }

    @Test
    fun pendingRequestBoundsMemoryWithoutSplittingSurrogatePairsAndCleansControlChars() {
        val window = TranscriptWindow()
        window.append(user = true, delta = "a" + "🚀".repeat(5_000) + "\u0000\n  done")
        val request = window.takeRequest()!!
        assertTrue(request.endsWith(" done"))
        assertFalse(request.contains('\u0000'))
        assertFalse(request.contains('\n'))
        assertNoUnpairedSurrogates(request)
        assertNull(window.takeRequest())

        // Control-only or whitespace-only assistant deltas do not break user turns in context().
        val cleanWindow = TranscriptWindow()
        cleanWindow.append(user = true, delta = "Hello\n\tworld\u0000")
        cleanWindow.append(user = false, delta = "\u0000  \n ")
        cleanWindow.append(user = true, delta = " again")
        assertEquals("User: Hello world again", cleanWindow.context())
        assertEquals("Hello world again", cleanWindow.takeRequest())
    }

    @Test
    fun endToEndFlowCombinesLiveWireAndTranscriptWindow() {
        val wire = LiveWire(subscription = true)
        val window = TranscriptWindow()

        assertEquals(LiveEvent.Started(), wire.accept("""{"type":"session.started"}"""))

        val incoming = listOf(
            """{"type":"input_transcript.added","item":{"text":"Erstell"}}""",
            """{"type":"input_transcript.added","item":{"text":"e bitte"}}""",
            """{"type":"delegation.created","item":{"id":"del_e2e","type":"delegation","target":"client"}}""",
            // Late fragment collected during parent's brief post-delegation delay:
            """{"type":"input_transcript.added","item":{"text":" einen Termin"}}""",
            // Duplicate delegation ignored:
            """{"type":"delegation.created","item":{"id":"del_e2e","type":"delegation","target":"client"}}""",
        )

        var delegatedId: String? = null
        var delegateCount = 0
        for (raw in incoming) {
            when (val ev = wire.accept(raw)) {
                is LiveEvent.Transcript -> window.append(ev.user, ev.delta)
                is LiveEvent.Delegate -> {
                    delegatedId = ev.id
                    delegateCount++
                }
                else -> {}
            }
        }

        assertEquals("del_e2e", delegatedId)
        assertEquals(1, delegateCount)
        assertEquals("Erstelle bitte einen Termin", window.takeRequest())
        assertNull(window.takeRequest())
        assertEquals("User: Erstelle bitte einen Termin", window.context())

        val feedbackFrames = wire.feedback(delegatedId, "Termin wurde für morgen angelegt.", speak = true)
        assertEquals(1, feedbackFrames.size)
        val parsed = JSONObject(feedbackFrames.single())
        assertEquals("delegation.context.append", parsed.getString("type"))
        assertEquals("del_e2e", parsed.getString("delegation_item_id"))
        assertEquals("speakable", parsed.getString("channel"))

        assertNotEquals(parsed.getString("event_id"), JSONObject(wire.close()).getString("event_id"))
        assertEquals(LiveEvent.Closed(), wire.accept("""{"type":"session.closed"}"""))
    }

    private fun assertUniqueNonBlankEventIds(vararg payloads: JSONObject) {
        val ids = HashSet<String>()
        for (payload in payloads) {
            val id = payload.getString("event_id")
            assertTrue("Expected non-blank event_id", id.isNotBlank())
            assertTrue("Expected unique event_id, duplicate: $id", ids.add(id))
        }
    }

    private fun assertNoUnpairedSurrogates(text: String) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue(
                    "Dangling high surrogate at index $i",
                    i + 1 < text.length && Character.isLowSurrogate(text[i + 1]),
                )
                i += 2
            } else {
                assertFalse("Dangling low surrogate at index $i", Character.isLowSurrogate(ch))
                i += 1
            }
        }
    }
}
