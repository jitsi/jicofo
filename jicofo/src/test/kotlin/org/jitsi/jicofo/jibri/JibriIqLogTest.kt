/*
 * Jicofo, the Jitsi Conference Focus.
 *
 * Copyright @ 2026 - present 8x8, Inc.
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
package org.jitsi.jicofo.jibri

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.jitsi.xmpp.extensions.jibri.JibriIq

class JibriIqLogTest : ShouldSpec() {
    init {
        context("The XML of a Jibri IQ for logging") {
            val iq = JibriIq().apply {
                action = JibriIq.Action.START
                recordingMode = JibriIq.RecordingMode.STREAM
                streamId = "rtmp://example.com/live/secret-stream-key"
                appData = """{"file_recording_metadata":{"upload_credentials":{"token":"secret-token's"}}}"""
                sessionId = "session-1"
            }
            val xml = iq.toXmlForLog()

            should("not contain the stream key") {
                xml shouldNotContain "secret-stream-key"
            }
            should("not contain the app data") {
                xml shouldNotContain "secret-token"
                xml shouldNotContain "upload_credentials"
            }
            should("keep the other attributes") {
                xml shouldContain "action='start'"
                xml shouldContain "session_id='session-1'"
                xml shouldContain "streamid='***'"
                xml shouldContain "app_data='***'"
            }
        }
    }
}
