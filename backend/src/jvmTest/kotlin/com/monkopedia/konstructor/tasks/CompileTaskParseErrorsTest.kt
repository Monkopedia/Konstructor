/*
 * Copyright 2022 Jason Monk
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.monkopedia.konstructor.tasks

import com.monkopedia.kcsg.KcsgScript
import com.monkopedia.konstructor.common.MessageImportance.ERROR
import com.monkopedia.konstructor.common.MessageImportance.WARNING
import com.monkopedia.konstructor.testutil.recordFailures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class CompileTaskParseErrorsTest {

    private val headerLines = KcsgScript.HEADER.split("\n").size

    @Test
    fun testParseEmptyOutput() {
        val output = ""
        val result = CompileTask.parseErrors(output)
        assertTrue(result.isEmpty())
    }

    /**
     * konstructor#131: every compile's stderr ends in a newline (or is empty), and each of
     * those used to log an empty ERROR line. The sentinel is logged through the same path
     * last, so seeing it shows the recorder was listening for the blank lines too.
     */
    @Test
    fun testBlankLinesAreNotLoggedAsErrors() = runBlocking {
        val sentinel = "parse-errors-sentinel-131"
        val recorder = recordFailures {
            CompileTask.parseErrors("", isError = true)
            CompileTask.parseErrors("first\n\n", isError = true)
            CompileTask.parseErrors("$sentinel\n", isError = true)
            assertTrue(awaitErrorLog(sentinel), "the recorder never saw the sentinel")
            delay(500)
        }
        assertTrue(
            recorder.errorLogs.none { it.isBlank() },
            "blank ERROR lines logged: ${recorder.errorLogs.map { "'$it'" }}"
        )
    }

    @Test
    fun testParseErrorPrefixed() {
        val output = "error: something went wrong"
        val result = CompileTask.parseErrors(output)
        assertEquals(1, result.size)
        assertEquals("error: something went wrong", result[0].message)
        assertEquals(ERROR, result[0].importance)
    }

    @Test
    fun testParseWarningPrefixed() {
        val output = "warning: deprecated"
        val result = CompileTask.parseErrors(output)
        assertEquals(1, result.size)
        assertEquals("warning: deprecated", result[0].message)
        assertEquals(WARNING, result[0].importance)
    }

    @Test
    fun testParseRegexError() {
        val line = headerLines + 5
        val output = "file.kt:$line:5: some error message"
        val result = CompileTask.parseErrors(output)
        assertEquals(1, result.size)
        assertEquals("some error message", result[0].message)
        assertEquals(5, result[0].line)
        assertEquals(5, result[0].char)
        assertEquals(ERROR, result[0].importance)
    }

    @Test
    fun testParseRegexWarning() {
        val line = headerLines + 3
        val output = "file.kt:$line:10: warning: something"
        val result = CompileTask.parseErrors(output)
        assertEquals(1, result.size)
        assertEquals("warning: something", result[0].message)
        assertEquals(WARNING, result[0].importance)
    }

    @Test
    fun testParseErrorInHeaderRegion() {
        val line = headerLines - 1
        val output = "file.kt:$line:3: bad syntax"
        val result = CompileTask.parseErrors(output)
        assertEquals(1, result.size)
        assertEquals("Internal error: bad syntax", result[0].message)
        assertEquals(0, result[0].line)
        assertEquals(0, result[0].char)
    }

    @Test
    fun testParseMixedOutput() {
        val errorLine = headerLines + 1
        val input = """
            error: global error
            warning: global warning
            file.kt:$errorLine:2: actual error
        """.trimIndent()
        val output = input
        val result = CompileTask.parseErrors(output)
        assertEquals(3, result.size)
        assertEquals(ERROR, result[0].importance)
        assertEquals(WARNING, result[1].importance)
        assertEquals(ERROR, result[2].importance)
    }

    @Test
    fun testNonMatchingLinesIgnored() {
        val input = """
            some random output
            another line
            Compilation completed
        """.trimIndent()
        val output = input
        val result = CompileTask.parseErrors(output)
        assertTrue(result.isEmpty())
    }
}
