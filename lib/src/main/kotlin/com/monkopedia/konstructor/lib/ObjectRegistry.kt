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
package com.monkopedia.konstructor.lib

import com.monkopedia.kcsg.KcsgScript
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.ksrpcEnvironment
import com.monkopedia.ksrpc.sockets.asConnection
import com.monkopedia.ksrpc.use
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory

fun runKonstruction(args: Array<String>, script: KcsgScript, exec: KcsgScript.() -> Unit) {
    runBlocking {
        LoggerFactory.getILoggerFactory()
        // stdout is the ksrpc channel. Keep the real stream for ksrpc and point
        // System.out at stderr (which the host drains) so user-script prints
        // can't inject bytes into the packet stream (#185).
        val rpcOut = System.out
        System.setOut(System.err)
        (System.`in` to rpcOut).asConnection(ksrpcEnvironment { }).use { connection ->
            connection.registerDefault(ScriptServiceImpl(script, exec) as ScriptService)
            awaitCancellation()
        }
    }
}
