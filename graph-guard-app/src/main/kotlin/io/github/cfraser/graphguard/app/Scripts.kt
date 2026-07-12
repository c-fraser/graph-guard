/*
Copyright 2023 c-fraser

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
*/
package io.github.cfraser.graphguard.app

import io.github.cfraser.graphguard.Bolt
import io.github.cfraser.graphguard.Server
import io.github.cfraser.graphguard.Server.Plugin.DSL.plugin
import io.github.cfraser.graphguard.plugin.Script
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A [Server.Plugin] that dynamically loads [io.github.cfraser.graphguard.plugin.Script] plugins.
 */
internal object Scripts : Server.Plugin {

  private data class Loaded(val script: String?, val plugin: Server.Plugin)

  private val mutex = Mutex()

  private var loaded = Loaded(null, plugin {})

  suspend fun getPlugin(): String? = mutex.withLock { loaded.script }

  suspend fun load(script: String?) {
    if (script == null) {
      mutex.withLock { loaded = Loaded(script, plugin {}) }
      return
    }
    val plugin = withContext(Dispatchers.IO) { Script.evaluate(script) }
    mutex.withLock { loaded = Loaded(script, plugin) }
  }

  override suspend fun intercept(session: Bolt.Session, message: Bolt.Message) =
    mutex.withLock { loaded.plugin }.intercept(session, message)

  override suspend fun observe(event: Server.Event) =
    mutex.withLock { loaded.plugin }.observe(event)
}
