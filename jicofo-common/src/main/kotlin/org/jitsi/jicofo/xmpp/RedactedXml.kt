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
package org.jitsi.jicofo.xmpp

import org.jitsi.xmpp.util.RedactColibri
import org.jivesoftware.smack.packet.Stanza
import org.jivesoftware.smack.packet.TopLevelStreamElement
import java.io.StringReader
import java.io.StringWriter
import javax.xml.XMLConstants
import javax.xml.transform.TransformerFactory
import javax.xml.transform.stream.StreamResult
import javax.xml.transform.stream.StreamSource

private val jibriCredentialAttribute = Regex("""\s(?:streamid|app_data)\s*=""")

private val jibriCredentials by lazy {
    val stylesheet = """
        <xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
          <xsl:output method="xml" omit-xml-declaration="yes"/>
          <xsl:template match="@*|node()">
            <xsl:copy><xsl:apply-templates select="@*|node()"/></xsl:copy>
          </xsl:template>
          <xsl:template match="@streamid|@app_data">
            <xsl:attribute name="{name()}">[redacted]</xsl:attribute>
          </xsl:template>
        </xsl:stylesheet>
    """.trimIndent()
    TransformerFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "")
    }.newTemplates(StreamSource(StringReader(stylesheet)))
}

/**
 * The element as XML for logging, with Colibri header values, conference tokens, Jibri stream keys and upload
 * credentials redacted. If a redaction fails, the log contains a placeholder identifying the stanza.
 */
fun TopLevelStreamElement.toRedactedXml(): String =
    redactXml(toXML().toString(), (this as? Stanza)?.let { "${it.elementName} ${it.stanzaId}" } ?: elementName)

/**
 * [xml] with sensitive attributes redacted. Each XML transform runs only when its input contains the relevant
 * attributes or elements. If the XML cannot be transformed, [label] identifies it in the placeholder.
 */
fun redactXml(xml: String, label: String = "stanza"): String = try {
    var redacted = xml
    if (redacted.contains("http-header")) {
        redacted = RedactColibri.redactHttpHeaderValues(redacted)
    }
    if (redacted.contains("token=")) {
        redacted = RedactColibri.redactToken(redacted)
    }
    if (jibriCredentialAttribute.containsMatchIn(redacted)) {
        val writer = StringWriter()
        jibriCredentials.newTransformer().transform(StreamSource(StringReader(redacted)), StreamResult(writer))
        redacted = writer.toString()
    }
    redacted
} catch (e: Exception) {
    "[$label could not be redacted: ${e.javaClass.simpleName}]"
}
