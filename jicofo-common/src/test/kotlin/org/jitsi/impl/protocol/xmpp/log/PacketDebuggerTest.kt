/*
 * Jicofo, the Jitsi Conference Focus.
 *
 * Copyright @ 2026 - present 8x8, Inc
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jitsi.impl.protocol.xmpp.log

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.jitsi.jicofo.util.captureLogs
import org.jitsi.jicofo.xmpp.toRedactedXml
import org.jitsi.xmpp.extensions.colibri2.ConferenceModifyIQ
import org.jitsi.xmpp.extensions.colibri2.Connect
import org.jitsi.xmpp.extensions.jibri.JibriIq
import org.jitsi.xmpp.extensions.jitsimeet.ConferenceIq
import org.jxmpp.jid.impl.JidCreate
import java.net.URI
import java.util.logging.Logger

class PacketDebuggerTest : ShouldSpec({
    should("redact Jibri credentials in both received and sent packets") {
        val debugger = PacketDebugger(mockk(relaxed = true), "test")
        val iq = JibriIq().apply {
            action = JibriIq.Action.START
            sessionId = "session-1"
            streamId = "rtmp://example.com/live/secret-stream-key"
            appData = """{"upload_credentials":{"token":"secret-token's"}}"""
        }

        val log = captureLogs(Logger.getLogger(PacketDebugger::class.java.name)) {
            debugger.onIncomingStreamElement(iq)
            debugger.onOutgoingStreamElement(iq)
        }
        for (prefix in listOf("RCV PKT", "SENT PKT")) {
            val packet = log.lineSequence().single { it.contains("$prefix (test)") }
            packet shouldContain "action=\"start\""
            packet shouldContain "session_id=\"session-1\""
            packet shouldContain "streamid=\"[redacted]\""
            packet shouldContain "app_data=\"[redacted]\""
        }
        log shouldNotContain "secret-stream-key"
        log shouldNotContain "upload_credentials"
        log shouldNotContain "secret-token"
    }

    should("redact the token attribute of a logged ConferenceIq, as done by PacketDebugger") {
        val token = "eyJhbGciOiJIUzI1NiJ9.super-secret-jwt"
        val iq = ConferenceIq().apply {
            room = JidCreate.entityBareFrom("room@conference.example.com")
            this.token = token
            stanzaId = "id1"
        }

        val redacted = iq.toRedactedXml()

        redacted shouldNotContain token
        redacted shouldContain "room=\"room@conference.example.com\""
        redacted shouldContain "token=\"[redacted]\""
    }

    should("redact a colibri connect's header values, as done by PacketDebugger") {
        val connect = Connect(
            id = "agent-1",
            url = URI("wss://relay.example.com/agent"),
            protocol = Connect.Protocols.MEDIAJSON,
            type = Connect.Types.AGENT,
            audio = true
        ).apply { addHttpHeader("X-Agent-Token", "s3cret-token") }
        val iq = ConferenceModifyIQ.builder("id").setMeetingId("m").addConnect(connect).build()

        val redacted = iq.toRedactedXml()

        redacted shouldNotContain "s3cret-token"
        redacted shouldContain "value=\"[redacted]\""
    }
})
