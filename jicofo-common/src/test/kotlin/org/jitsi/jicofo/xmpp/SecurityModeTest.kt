/*
 * Jicofo, the Jitsi Conference Focus.
 *
 * Copyright @ 2026-Present 8x8, Inc.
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
package org.jitsi.jicofo.xmpp

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.jitsi.utils.logging2.createLogger
import org.jivesoftware.smack.ConnectionConfiguration.SecurityMode
import org.jxmpp.jid.impl.JidCreate

class SecurityModeTest : ShouldSpec() {
    init {
        context("securityMode") {
            should("be disabled when use-tls is false") {
                securityMode(useTls = false, hostname = "xmpp.example.com") { false } shouldBe SecurityMode.disabled
                securityMode(useTls = false, hostname = "localhost") { true } shouldBe SecurityMode.disabled
            }
            should("be required for a host that is not loopback") {
                securityMode(useTls = true, hostname = "xmpp.example.com") { false } shouldBe SecurityMode.required
            }
            should("be ifpossible for a loopback host") {
                securityMode(useTls = true, hostname = "localhost") { true } shouldBe SecurityMode.ifpossible
            }
            should("use isLoopbackHost by default") {
                securityMode(useTls = true, hostname = "127.0.0.1") shouldBe SecurityMode.ifpossible
                securityMode(useTls = true, hostname = "::1") shouldBe SecurityMode.ifpossible
                securityMode(useTls = true, hostname = "192.0.2.10") shouldBe SecurityMode.required
                securityMode(useTls = true, hostname = "xmpp.example.com") shouldBe SecurityMode.required
            }
        }
        context("isLoopbackHost") {
            should("accept localhost") {
                isLoopbackHost("localhost") shouldBe true
                isLoopbackHost("LocalHost") shouldBe true
                isLoopbackHost("localhost.") shouldBe true
            }
            should("accept literal loopback addresses") {
                isLoopbackHost("127.0.0.1") shouldBe true
                isLoopbackHost("127.1.2.3") shouldBe true
                isLoopbackHost("::1") shouldBe true
                isLoopbackHost("0:0:0:0:0:0:0:1") shouldBe true
                isLoopbackHost("[::1]") shouldBe true
            }
            should("reject other literal addresses") {
                isLoopbackHost("192.0.2.10") shouldBe false
                isLoopbackHost("0.0.0.0") shouldBe false
                isLoopbackHost("::") shouldBe false
                isLoopbackHost("2001:db8::10") shouldBe false
            }
            should("reject any other name, without a DNS lookup") {
                isLoopbackHost("xmpp.example.com") shouldBe false
                isLoopbackHost("localhost.example.com") shouldBe false
                isLoopbackHost("127.0.0.1.example.com") shouldBe false
                isLoopbackHost("") shouldBe false
            }
        }
        context("createConnectionConfiguration") {
            val logger = createLogger()
            fun config(hostname: String, useTls: Boolean = true) = mockk<XmppConnectionConfig> {
                every { this@mockk.hostname } returns hostname
                every { port } returns 5222
                every { domain } returns JidCreate.domainBareFrom("auth.example.com")
                every { this@mockk.useTls } returns useTls
                every { password } returns "password"
                every { disableCertificateVerification } returns false
                every { name } returns "test"
            }

            should("require TLS for a host that is not loopback") {
                createConnectionConfiguration(config("192.0.2.10"), logger).securityMode shouldBe
                    SecurityMode.required
            }
            should("use TLS if possible for a loopback host") {
                createConnectionConfiguration(config("127.0.0.1"), logger).securityMode shouldBe
                    SecurityMode.ifpossible
            }
            should("disable TLS when use-tls is false") {
                createConnectionConfiguration(config("192.0.2.10", useTls = false), logger).securityMode shouldBe
                    SecurityMode.disabled
            }
        }
    }
}
