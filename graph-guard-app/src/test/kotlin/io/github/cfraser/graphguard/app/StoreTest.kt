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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class StoreTest : FunSpec() {

  private val db: Path
    get() = Files.createTempFile("graph-guard-store-test", ".db")

  init {
    test("append message trims to the limit and emits the current snapshot, newest first") {
      val store = Store(db, messagesLimit = 3, violationsLimit = 3, queriesLimit = 3)
      (1..5).forEach { i -> store.appendMessage(buildJsonObject { put("i", i) }) }
      store.recentMessages().first().map { it.jsonObject.getValue("i").jsonPrimitive.int } shouldBe
        listOf(5, 4, 3)
    }

    test("upsert violation updates lastSeenAt and dedupes by key in place") {
      val store = Store(db, messagesLimit = 3, violationsLimit = 3, queriesLimit = 3)
      store.upsertViolation("key-1", buildJsonObject { put("i", 1) }, lastSeenAt = 1)
      store.upsertViolation("key-2", buildJsonObject { put("i", 1) }, lastSeenAt = 2)
      store.upsertViolation("key-1", buildJsonObject { put("i", 2) }, lastSeenAt = 3)
      store.recentViolations().first().map {
        it.jsonObject.getValue("i").jsonPrimitive.int
      } shouldBe listOf(2, 1)
    }

    test("trim violations keeps the most recently seen, regardless of insertion order") {
      val store = Store(db, messagesLimit = 3, violationsLimit = 2, queriesLimit = 3)
      store.upsertViolation("key-1", buildJsonObject { put("i", 1) }, lastSeenAt = 1)
      store.upsertViolation("key-2", buildJsonObject { put("i", 2) }, lastSeenAt = 2)
      store.upsertViolation("key-3", buildJsonObject { put("i", 3) }, lastSeenAt = 3)
      store.upsertViolation("key-1", buildJsonObject { put("i", 1) }, lastSeenAt = 4)
      store.recentViolations().first().map {
        it.jsonObject.getValue("i").jsonPrimitive.int
      } shouldBe listOf(1, 3)
    }

    test("append query then complete updates the row in place, without changing its position") {
      val store = Store(db, messagesLimit = 3, violationsLimit = 3, queriesLimit = 3)
      store.appendQuery(1, buildJsonObject { put("state", "pending") })
      store.appendQuery(2, buildJsonObject { put("state", "pending") })
      store.completeQuery(1, buildJsonObject { put("state", "resolved") })
      store.recentQueries().first().map {
        it.jsonObject.getValue("state").jsonPrimitive.content
      } shouldBe listOf("pending", "resolved")
    }

    test("a null path backs the store with an in-memory database") {
      val store = Store(path = null, messagesLimit = 2, violationsLimit = 2, queriesLimit = 2)
      store.appendMessage(buildJsonObject { put("i", 1) })
      store.recentMessages().first().map { it.jsonObject.getValue("i").jsonPrimitive.int } shouldBe
        listOf(1)
    }
  }
}
