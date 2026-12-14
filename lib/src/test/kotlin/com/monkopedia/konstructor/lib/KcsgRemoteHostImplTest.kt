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
@file:OptIn(ExperimentalCoroutinesApi::class)

package com.monkopedia.konstructor.lib

import com.monkopedia.kcsg.CSG
import com.monkopedia.kcsg.KcsgScript
import com.monkopedia.kcsg.cube
import com.monkopedia.kcsg.xyz
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class KcsgRemoteHostImplTest {

    private lateinit var dir: File
    private val thread = BlockableThread("host-test")
    private val hostService = FakeHostService()
    private val host = KcsgRemoteHostImpl(hostService, thread)

    @BeforeTest
    fun setUp() {
        dir = kotlin.io.path.createTempDirectory("kcsg-remote-host-").toFile()
    }

    @AfterTest
    fun tearDown() {
        thread.close()
        dir.deleteRecursively()
    }

    /** Every host call blocks on [thread], exactly as script code does in production. */
    private fun <T> onScriptThread(block: () -> T): T =
        runBlocking { withContext(thread.dispatcher) { block() } }

    @Test
    fun supportsCachingIsTheHostsAnswer() {
        hostService.caching = true
        assertTrue(onScriptThread { host.supportsCaching })
        hostService.caching = false
        assertFalse(onScriptThread { host.supportsCaching })
    }

    @Test
    fun aCacheMissIsNull() {
        assertNull(onScriptThread { host.checkCached("abc") })
        assertEquals(listOf("abc"), hostService.checked)
    }

    @Test
    fun aCacheEntryWhoseFileIsGoneIsAMiss() {
        // The host answers with where the entry would live; it must not be trusted to exist.
        hostService.cached["abc"] = File(dir, "abc.stl").absolutePath
        assertNull(onScriptThread { host.checkCached("abc") })
    }

    @Test
    fun storedGeometryIsServedBackOnTheNextLookup() {
        val stored = File(dir, "abc.stl")
        hostService.storeAt = { stored.absolutePath }
        val cube = unitCube()

        onScriptThread { host.storeCached("abc", cube) }
        assertEquals(cube.toStlString(), stored.readText())

        hostService.cached["abc"] = stored.absolutePath
        val hit = assertNotNull(onScriptThread { host.checkCached("abc") })
        assertEquals(cube.polygons.size, hit.polygons.size)
    }

    @Test
    fun storeCachedReplacesAStaleEntry() {
        val stored = File(dir, "abc.stl")
        stored.writeText("solid truncated\n")
        hostService.storeAt = { stored.absolutePath }

        val cube = unitCube()
        onScriptThread { host.storeCached("abc", cube) }

        assertEquals(cube.toStlString(), stored.readText())
        assertEquals(listOf("abc.stl"), dir.list()!!.toList(), "no temp file may be left")
    }

    @Test
    fun aRenderWithCachingStoresThenReusesItsResult() {
        // The whole path a user script takes: kcsg asks the host for the hash, misses,
        // renders and stores; a second run of the same script hits the stored file.
        hostService.caching = true
        val stored = File(dir, "entry.stl")
        hostService.storeAt = { stored.absolutePath }

        val first = onScriptThread { cubeScript().generateTarget("box") }
        assertTrue(stored.exists(), "the render must be stored")
        val hash = hostService.stored.single()
        assertEquals(listOf(hash), hostService.checked)

        hostService.cached[hash] = stored.absolutePath
        val second = onScriptThread { cubeScript().generateTarget("box") }
        assertEquals(listOf(hash), hostService.stored, "a cache hit must not store again")
        assertEquals(first.polygons.size, second.polygons.size)
    }

    @Test
    fun anUnknownStlFailsToResolve() {
        val e = assertFailsWith<IllegalStateException> { onScriptThread { host.findStl("nope") } }
        assertEquals("Cannot resolve STL nope", e.message)
    }

    @Test
    fun anStlWhoseFileIsGoneFailsToResolve() {
        hostService.stls["gone"] = File(dir, "content.csgs").absolutePath
        val e = assertFailsWith<IllegalStateException> { onScriptThread { host.findStl("gone") } }
        assertEquals("Cannot resolve STL gone", e.message)
    }

    @Test
    fun anStlIsCopiedBesideItsSourceWithAnStlExtension() {
        // The host hands back the konstruction's content file (content.csgs); kcsg's STL
        // reader needs a .stl, so the content is copied to a sibling, replacing any old copy.
        val source = File(dir, "content.csgs").apply { writeText(unitCube().toStlString()) }
        File(dir, "content.stl").writeText("stale")
        hostService.stls["part"] = source.absolutePath

        val path = onScriptThread { host.findStl("part") }

        val copy = File(dir, "content.stl")
        assertEquals(copy.absolutePath, path.toString())
        assertEquals(source.readText(), copy.readText())
        assertTrue(source.exists(), "the source must be left in place")
    }

    @Test
    fun stlVersionPassesThroughAndAnUnknownStlHasAnEmptyVersion() {
        hostService.stlVersions["part"] = "123:456"
        assertEquals("123:456", onScriptThread { host.stlVersion("part") })
        assertEquals("", onScriptThread { host.stlVersion("nope") })
    }

    /** Rendered with kcsg's default host, so it needs no script thread. */
    private fun unitCube(): CSG = cubeScript(KcsgScript()).generateTarget("box")

    private fun cubeScript(script: KcsgScript = KcsgScript(host)) = script.apply {
        val box by primitive { cube { dimensions = xyz(1.0, 2.0, 3.0) } }
        export("box")
    }
}

/** Records what the script asked of the host and answers from plain maps. */
internal class FakeHostService : HostService {
    var caching = false
    val cached = mutableMapOf<String, String>()
    var storeAt: (hash: String) -> String = { error("no store location for $it") }
    val stls = mutableMapOf<String, String>()
    val stlVersions = mutableMapOf<String, String>()
    val checked = mutableListOf<String>()
    val stored = mutableListOf<String>()

    override suspend fun supportsCaching(u: Unit): Boolean = caching

    override suspend fun checkCached(hash: String): String? {
        checked += hash
        return cached[hash]
    }

    override suspend fun findStl(stlName: String): String? = stls[stlName]

    override suspend fun stlVersion(stlName: String): String? = stlVersions[stlName]

    override suspend fun storeCached(hash: String): String {
        stored += hash
        return storeAt(hash)
    }

    override suspend fun findScript(csgsName: String): ScriptService = error("no script $csgsName")
}
