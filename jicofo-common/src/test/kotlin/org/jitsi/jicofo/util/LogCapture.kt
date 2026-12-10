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
package org.jitsi.jicofo.util

import java.io.ByteArrayOutputStream
import java.util.logging.Level
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import java.util.logging.StreamHandler

/** Capture messages including DEBUG from one logger for the duration of [block]. */
fun captureLogs(logger: Logger, block: () -> Unit): String {
    val previousLevel = logger.level
    val output = ByteArrayOutputStream()
    val handler = StreamHandler(output, SimpleFormatter()).apply {
        level = Level.ALL
        encoding = "UTF-8"
    }
    logger.addHandler(handler)
    try {
        logger.level = Level.ALL
        block()
    } finally {
        logger.level = previousLevel
        logger.removeHandler(handler)
        handler.close()
    }
    return output.toString(Charsets.UTF_8)
}
