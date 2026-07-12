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

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.cfraser.graphguard.app.db.Database
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * [Store] persists [Web] data to a SQLite database, and reactively re-queries whenever that data
 * changes.
 *
 * @property messagesLimit the maximum number of messages to retain
 * @property violationsLimit the maximum number of violations to retain
 * @property queriesLimit the maximum number of queries to retain
 */
internal class Store(
  path: Path?,
  private val messagesLimit: Int,
  private val violationsLimit: Int,
  private val queriesLimit: Int,
) : AutoCloseable {

  /**
   * The [SqlDriver] for the SQLite database at [Path], or an in-memory database, initialized with
   * the [Database] schema.
   */
  @Suppress("SqlNoDataSourceInspection")
  private val driver: SqlDriver =
    JdbcSqliteDriver(
        path?.let { "jdbc:sqlite:${it.toAbsolutePath()}" } ?: JdbcSqliteDriver.IN_MEMORY
      )
      .apply {
        path?.toAbsolutePath()?.parent?.also(Files::createDirectories)
        execute(null, "PRAGMA journal_mode = WAL", 0)
        execute(null, "PRAGMA busy_timeout = 5000", 0)
        val version =
          executeQuery(
              null,
              "PRAGMA user_version",
              { cursor ->
                QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L)
              },
              0,
            )
            .value
        if (version == 0L) {
          Database.Schema.create(this)
          execute(null, "PRAGMA user_version = ${Database.Schema.version}", 0)
        }
      }

  /** The generated SQLDelight query API for the [Database]. */
  private val queries = Database(driver).storeQueries

  /** Confines all [driver] access to a single thread. */
  private val dispatcher = Dispatchers.IO.limitedParallelism(1)

  /** Persist the [message], trimming to [messagesLimit] rows. */
  suspend fun appendMessage(message: JsonObject) {
    withContext(dispatcher) {
      queries.transaction {
        queries.insertMessage("$message", System.currentTimeMillis())
        queries.trimMessages(messagesLimit.toLong())
      }
    }
  }

  /** Persist the [violation] for the [key], updating its [lastSeenAt] if already seen. */
  suspend fun upsertViolation(key: String, violation: JsonObject, lastSeenAt: Long) {
    withContext(dispatcher) {
      queries.transaction {
        queries.upsertViolation(key, "$violation", lastSeenAt)
        queries.trimViolations(violationsLimit.toLong())
      }
    }
  }

  /** Persist the pending [query] for the [queryId], trimming to [queriesLimit] rows. */
  suspend fun appendQuery(queryId: Long, query: JsonObject) {
    withContext(dispatcher) {
      queries.transaction {
        queries.insertQuery(queryId, "$query", System.currentTimeMillis())
        queries.trimQueries(queriesLimit.toLong())
      }
    }
  }

  /** Update the [queryId] row with its resolved [query]. */
  suspend fun completeQuery(queryId: Long, query: JsonObject) {
    withContext(dispatcher) { queries.completeQuery("$query", queryId) }
  }

  /**
   * The highest persisted `queryId`, or `0` if there are none; prevents collisions with rows
   * already in this [Store].
   */
  fun maxQueryId(): Long = runBlocking(dispatcher) { queries.maxQueryId().executeAsOne() }

  /** A [Flow] of the recent messages, newest first, re-emitted whenever they change. */
  fun recentMessages(): Flow<List<JsonObject>> =
    queries.recentMessages().asFlow().mapToList(dispatcher).map { it.toJsonObjects() }

  /**
   * A [Flow] of the recent violations, most recently seen first, re-emitted whenever they change.
   */
  fun recentViolations(): Flow<List<JsonObject>> =
    queries.recentViolations().asFlow().mapToList(dispatcher).map { it.toJsonObjects() }

  /** A [Flow] of the recent queries, newest first, re-emitted whenever they change. */
  fun recentQueries(): Flow<List<JsonObject>> =
    queries.recentQueries().asFlow().mapToList(dispatcher).map { it.toJsonObjects() }

  override fun close() {
    driver.close()
  }

  private companion object {

    /** Convert the [List] of serialized JSON to a [List] of deserialized [JsonObject]s. */
    fun List<String>.toJsonObjects(): List<JsonObject> = map(Json::decodeFromString)
  }
}
