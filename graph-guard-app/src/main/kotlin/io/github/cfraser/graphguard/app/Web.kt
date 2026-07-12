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
@file:OptIn(Internal::class, ExperimentalAtomicApi::class)

package io.github.cfraser.graphguard.app

import com.github.benmanes.caffeine.cache.Caffeine
import io.github.cfraser.graphguard.Bolt
import io.github.cfraser.graphguard.Server
import io.github.cfraser.graphguard.app.Web.Companion.flatten
import io.github.cfraser.graphguard.app.Web.Message.Direction.ReceivedFromClient
import io.github.cfraser.graphguard.app.Web.Message.Direction.ReceivedFromGraph
import io.github.cfraser.graphguard.app.Web.Message.Direction.SentToClient
import io.github.cfraser.graphguard.app.Web.Message.Direction.SentToGraph
import io.github.cfraser.graphguard.utils.Internal
import io.github.cfraser.graphguard.validate.Query as VQuery
import io.github.cfraser.graphguard.validate.Schema
import io.github.cfraser.graphguard.verify.Verifier
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import java.time.Duration
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.neo4j.driver.AuthTokens
import org.neo4j.driver.Driver
import org.neo4j.driver.GraphDatabase

/**
 * Start the [Web] application.
 *
 * @property port the port number to bind the [Web.server] to
 * @param schemaText the schema text used to validate queries
 * @property graphUri the Bolt URI of the graph being proxied
 * @property verifyOptions the [Command.VerifyOptions] for the [Verifier]
 * @property store the [Store] for [Web] data
 */
internal class Web(
  val port: Int,
  schemaText: String?,
  private val graphUri: String,
  private val verifyOptions: Command.VerifyOptions?,
  private val store: Store,
) : Server.Plugin, AutoCloseable {

  /** The lazily initialized [Schema]. */
  private val schema: Schema? by lazy { schemaText?.let(Schema::init) }

  /** The [CoroutineScope] backing [Web]'s background work. */
  private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

  /** The [kotlinx.coroutines.flow.SharedFlow] of [Store.recentMessages]. */
  private val messages: Flow<JsonObject> by lazy {
    scope.broadcast("messages", store.recentMessages())
  }

  /** The [kotlinx.coroutines.flow.SharedFlow] of [Store.recentViolations]. */
  private val violations: Flow<JsonObject> by lazy {
    scope.broadcast("violations", store.recentViolations())
  }

  /** The [kotlinx.coroutines.flow.SharedFlow] of [Store.recentQueries]. */
  private val queries: Flow<JsonObject> by lazy {
    scope.broadcast("queries", store.recentQueries())
  }

  /**
   * The [MutableSharedFlow] of the epoch-millisecond timestamp of the next scheduled
   * [Verifier.verify] run.
   *
   * > Not backed by [store]; the schedule is computed, not persisted data.
   */
  private val nextVerifyAt by lazy { MutableSharedFlow<JsonObject>(replay = 1) }

  /** A [Job], in the [scope], periodically running [Verifier.verify]. */
  private val verifyJob: Job? = verifyOptions?.let { options ->
    scope.launch {
      while (true) {
        verify()
        nextVerifyAt.emit(
          buildJsonObject {
            put("type", "nextVerify")
            put(
              "data",
              buildJsonObject {
                put(
                  "epochMs",
                  System.currentTimeMillis() + options.interval.inWholeMilliseconds,
                )
              },
            )
          }
        )
        delay(options.interval)
      }
    }
  }

  /** A [Mutex] to isolate [Verifier.verify] execution. */
  private val verifyMutex = Mutex()

  /** The [Driver] to use to [Verifier.verify] the graph. */
  private val driver: Driver? by lazy driver@{
    val options = verifyOptions ?: return@driver null
    GraphDatabase.driver(graphUri, AuthTokens.basic(options.user, options.password))
  }

  /** A [Mutex] synchronizing access to [recentLabels]. */
  private val labelsMutex = Mutex()

  /**
   * The recent node labels from [intercept]ed [Bolt.Run] messages.
   *
   * > Used to incrementally [Verifier.verify] the graph.
   */
  private val recentLabels = mutableSetOf<String>()

  /** An [AtomicLong] used to assign to the next [Query]. */
  private val nextQueryId = AtomicLong(store.maxQueryId() + 1)

  /**
   * Each active [Session], stored by [Bolt.Session.id].
   *
   * > Entries expire after 15 minutes of inactivity, so a session that disconnects without
   * > [Bolt.Goodbye] (a crash, a dropped connection) doesn't leak forever.
   */
  private val sessions =
    Caffeine.newBuilder().expireAfterAccess(Duration.ofMinutes(15)).build<String, Session>()

  /**
   * The [io.ktor.server.engine.EmbeddedServer] serving the web resources and the corresponding API.
   */
  val server =
    embeddedServer(Netty, port) {
      install(WebSockets)
      routing {
        staticResources("/", "static")
        get("/api/schema") {
          when (val schema = schema) {
            null -> call.respond(HttpStatusCode.NoContent)
            else -> call.respondText("$schema")
          }
        }
        get("/api/plugin") {
          when (val plugin = Scripts.getPlugin()) {
            null -> call.respond(HttpStatusCode.NoContent)
            else -> call.respondText(plugin)
          }
        }
        post("/api/plugin") {
          val script = call.receiveText()
          Scripts.load(script.ifBlank { null })
          call.respond(HttpStatusCode.OK)
        }
        webSocket("/ws") {
          fun Flow<JsonObject>.publish() = launch {
            collect { jsonObject ->
              send(Frame.Text("$jsonObject"))
              flush()
            }
          }
          val messagesJob = messages.publish()
          val violationsJob = violations.publish()
          val queriesJob = queries.publish()
          val nextVerifyJob = verifyOptions?.let { _ -> nextVerifyAt.publish() }
          try {
            closeReason.await()
          } finally {
            messagesJob.cancel()
            violationsJob.cancel()
            queriesJob.cancel()
            nextVerifyJob?.cancel()
          }
        }
      }
    }

  override suspend fun intercept(session: Bolt.Session, message: Bolt.Message): Bolt.Message {
    if (message is Bolt.Run) {
      val labels = VQuery.parse(message.query)?.nodes.orEmpty()
      if (labels.isNotEmpty()) labelsMutex.withLock { recentLabels += labels }
    }
    return message
  }

  override suspend fun observe(event: Server.Event) {
    if (event !is Server.Proxied) return
    if (event.source is Server.Connection.Client)
      event.received.flatten().forEach { bolt ->
        publish(Message(event.session.id, ReceivedFromClient, bolt, "${event.source.address}"))
        if (bolt is Bolt.Request) trackRequest(event.session.id, bolt, "${event.source.address}")
      }
    if (event.destination is Server.Connection.Client) {
      event.sent.flatten().forEach { bolt ->
        publish(Message(event.session.id, SentToClient, bolt, "${event.destination.address}"))
      }
      publish(event.session.id, event.sent, "${event.destination.address}")
    }
    if (event.destination is Server.Connection.Graph)
      event.sent.flatten().forEach { bolt ->
        publish(Message(event.session.id, SentToGraph, bolt, "${event.destination.address}"))
      }
    if (event.source is Server.Connection.Graph)
      event.received.flatten().forEach { bolt ->
        publish(Message(event.session.id, ReceivedFromGraph, bolt, "${event.source.address}"))
      }
  }

  override fun close() {
    verifyJob?.cancel()
    scope.cancel()
    driver?.runCatching { close() }
  }

  /**
   * Track the [bolt] request in this session's [Session] so its response can later be correlated to
   * a [Query]; publish a new pending [Query] if [bolt] is a [Bolt.Run].
   *
   * > Called from [observe] with [Server.Proxied.received] -- the original, un-intercepted request
   * > -- so tracking doesn't depend on what a [Server.Plugin] earlier in the chain does to the
   * > message; a rejected [Bolt.Run] rewritten by [io.github.cfraser.graphguard.plugin.Validator]
   * > is still tracked here.
   */
  private suspend fun trackRequest(session: String, bolt: Bolt.Request, address: String) {
    // Bolt.Goodbye ends the session without a response, so there's nothing left to track
    if (bolt is Bolt.Goodbye) {
      sessions.invalidate(session)
      return
    }
    val id = if (bolt is Bolt.Run) nextQueryId.fetchAndIncrement() else 0L
    val tracked = sessions.get(session) { Session() }
    val query = tracked.track(id, bolt) ?: return
    publish(Query(query.id, session, query.run.query, query.run.parameters, address, null))
  }

  /** Persist the [message], which [store]'s [messages] flow then re-broadcasts. */
  private suspend fun publish(message: Message) {
    store.appendMessage(message.toJsonObject())
  }

  /** Persist the [query], which [store]'s [queries] flow then re-broadcasts. */
  private suspend fun publish(query: Query) {
    val json = query.toJsonObject()
    if (query.response == null) store.appendQuery(query.id, json)
    else store.completeQuery(query.id, json)
  }

  /** [publish] the resolved [bolt] response for a tracked [Query]. */
  private suspend fun publish(session: String, bolt: Bolt.Message, address: String) {
    val response = bolt.resolvable() ?: return
    val (id, run) = sessions.getIfPresent(session)?.resolve(response) ?: return
    publish(Query(id, session, run.query, run.parameters, address, response))
  }

  /** Persist the [violation], which [store]'s [violations] flow then re-broadcasts. */
  private suspend fun publish(violation: Violation) {
    store.upsertViolation(violation.key, violation.toJsonObject(), violation.lastSeenAt)
  }

  /** Run [Verifier.verify] with the [recentLabels] then [publish] any detected [Violation]s. */
  private suspend fun verify() {
    val driver = driver ?: return
    val schema = schema ?: return
    val verifier = Verifier(driver, schema)
    if (!verifyMutex.tryLock()) return
    try {
      val labels = labelsMutex.withLock { recentLabels.toSet().also { recentLabels.clear() } }
      verifier.verify(labels).forEach { violation ->
        publish(
          Violation(
            violation.schemaViolation.ruleViolation.message,
            violation.elementId,
            violation.entity?.name,
            violation.entity !is Schema.Violation.Entity.Relationship,
            System.currentTimeMillis(),
          )
        )
      }
    } finally {
      verifyMutex.unlock()
    }
  }

  /** A [Bolt.Message] proxied between the client and graph. */
  private data class Message(
    val session: String,
    val direction: Direction,
    val bolt: Bolt.Message,
    val address: String,
  ) {

    enum class Direction {
      ReceivedFromClient,
      SentToClient,
      SentToGraph,
      ReceivedFromGraph,
    }

    /** Convert this [Message] into a [JsonObject]. */
    fun toJsonObject(): JsonObject = buildJsonObject {
      put("session", session)
      put("direction", direction.name)
      put("address", address)
      put("bolt", bolt.toJsonObject())
    }
  }

  /**
   * A schema violation detected by [Verifier.verify].
   *
   * @property lastSeenAt the epoch-millisecond timestamp this violation was last detected
   */
  private data class Violation(
    val message: String,
    val elementId: String?,
    val name: String?,
    val isNode: Boolean,
    val lastSeenAt: Long,
  ) {

    /** A stable identity, independent of [lastSeenAt], used to dedupe recurring violations. */
    val key: String
      get() = listOf(message, elementId, name, isNode).joinToString("\u0000")

    /** Convert this [Violation] into a [JsonObject]. */
    fun toJsonObject(): JsonObject = buildJsonObject {
      put("message", message)
      put("elementId", elementId.toJsonElement())
      put("name", name.toJsonElement())
      put("isNode", isNode)
      put("lastSeenAt", lastSeenAt)
      put("matchQuery", matchQuery().toJsonElement())
    }

    /**
     * Build the Cypher `MATCH` query that looks up this [Violation]'s entity by
     * [Violation.elementId].
     */
    private fun matchQuery(): String? {
      // Cypher string literals escape \ and '; backtick-quoted identifiers escape ` by doubling it
      val id = elementId?.replace("\\", "\\\\")?.replace("'", "\\'") ?: return null
      val label = name?.replace("`", "``")?.let { ":`$it`" }.orEmpty()
      return if (isNode) "MATCH (n$label) WHERE elementId(n) = '$id' RETURN n"
      else "MATCH ()-[r$label]->() WHERE elementId(r) = '$id' RETURN r"
    }
  }

  /**
   * A [Bolt.Run] tracked by [trackRequest].
   *
   * > [response] is `null` until the query is resolved by [publish].
   */
  private data class Query(
    val id: Long,
    val session: String,
    val query: String,
    val parameters: Map<String, Any?>,
    val address: String,
    val response: Bolt.Message?,
  ) {

    /** Convert this [Query] into a [JsonObject]. */
    fun toJsonObject(): JsonObject = buildJsonObject {
      put("id", id)
      put("session", session)
      put("query", query)
      put("parameters", parameters.toJsonObject())
      put("address", address)
      put("response", response?.toJsonObject() ?: JsonNull)
      put("notifications", response.notifications())
    }
  }

  /**
   * A [Bolt sessions](https://neo4j.com/docs/bolt/current/bolt/message/#session)'s request/response
   * correlation state.
   *
   * > A session can pipeline multiple [Bolt.Run] requests before their responses arrive, but Neo4j
   * > processes each query's result stream to completion before starting the next, so at most one
   * > [Bolt.Run] per session is ever awaiting its [Bolt.Pull]/[Bolt.Discard].
   */
  private class Session {

    /**
     * The responses expected for this session's requests, in the order the requests were sent.
     *
     * > [Bolt](https://neo4j.com/docs/bolt/current/bolt/) guarantees responses arrive in request
     * > order, so this queue correlates each response with the request that triggered it.
     */
    private val pending = ArrayDeque<Pending>()

    /** The [Bolt.Run], by id, currently streaming results and awaiting its terminal response. */
    private var active: Pair<Long, Bolt.Run>? = null

    /**
     * Synchronizes [pending] and [active] access, since [track] and [resolve] are invoked from the
     * [Server] coroutines, which run concurrently.
     */
    private val mutex = Mutex()

    /**
     * Record the [id]'d [bolt] request, returning the newly started [Pending.Run] if any.
     *
     * > [id] is only used when [bolt] is a [Bolt.Run]; callers pass an arbitrary value otherwise.
     */
    suspend fun track(id: Long, bolt: Bolt.Message): Pending.Run? = mutex.withLock {
      val next =
        when (bolt) {
          is Bolt.Run -> Pending.Run(id, bolt).also { active = id to bolt }
          // don't clear `active` yet; a Pull/Discard may be answered with `has_more`, meaning
          // more Pull/Discard requests (for the same query) follow
          is Bolt.Discard,
          is Bolt.Pull ->
            active?.let { (id, run) -> Pending.Complete(id, run) } ?: Pending.Untracked
          else -> Pending.Untracked
        }
      pending.addLast(next)
      next as? Pending.Run
    }

    /**
     * Resolve the next queued response with [bolt], returning the completed query's ID and
     * [Bolt.Run] if [bolt] terminates it.
     *
     * - a [Bolt.Failure]/[Bolt.Ignored] answering the [Bolt.Run] itself means the query never ran
     * - a [Bolt.Success] answering the [Bolt.Run] itself just means it's now streaming; resolution
     *   waits for its [Bolt.Pull]/[Bolt.Discard]
     * - a [Bolt.Success] with `has_more` set answering [Bolt.Pull]/[Bolt.Discard] means more
     *   [Bolt.Pull]/[Bolt.Discard] requests are still to come
     * - a standalone [Bolt.Ignored] answering [Bolt.Pull]/[Bolt.Discard] carries no information
     *   about the query's outcome, so it's discarded rather than published
     */
    suspend fun resolve(bolt: Bolt.Message): Pair<Long, Bolt.Run>? = mutex.withLock {
      val resolved =
        when (val next = pending.removeFirstOrNull()) {
          is Pending.Run -> if (bolt is Bolt.Success) return null else next.id to next.run
          is Pending.Complete -> {
            if (bolt is Bolt.Ignored) return null
            if (bolt is Bolt.Success && bolt.metadata["has_more"] == true) return null
            next.id to next.run
          }
          Pending.Untracked,
          null -> return null
        }
      active = null
      resolved
    }

    /** A response expected for a previously tracked request. */
    sealed interface Pending {

      /** The *ack* expected for the [id]'d [Query]'s initial [run] request. */
      data class Run(val id: Long, val run: Bolt.Run) : Pending

      /** The terminal response expected for the [id]'d [Query]'s [Bolt.Pull]/[Bolt.Discard]. */
      data class Complete(val id: Long, val run: Bolt.Run) : Pending

      /** A response expected for a request unrelated to any [Query]. */
      data object Untracked : Pending
    }
  }

  private companion object {

    /** Broadcast the [source] as a `{"type": [type], "data": [...]}` [JsonObject] per emission. */
    private fun CoroutineScope.broadcast(
      type: String,
      source: Flow<List<JsonObject>>,
    ): Flow<JsonObject> =
      source
        .map { data ->
          buildJsonObject {
            put("type", type)
            put("data", JsonArray(data))
          }
        }
        .shareIn(this, SharingStarted.WhileSubscribed(), replay = 1)

    /**
     * Extract this [Bolt.Success]'s GQL-status notifications from its `"statuses"` metadata
     * entries.
     *
     * > Excludes the leading entry (always the overall query outcome, e.g. `"00000"`).
     */
    fun Bolt.Message?.notifications(): JsonArray {
      val statuses =
        (this as? Bolt.Success)?.metadata?.get("statuses") as? List<*> ?: emptyList<Any?>()
      return buildJsonArray {
        statuses.drop(1).filterIsInstance<Map<*, *>>().forEach { status ->
          add(
            buildJsonObject {
              put("gqlStatus", (status["gql_status"] as? String).orEmpty())
              put("title", (status["title"] as? String).toJsonElement())
              put("description", (status["status_description"] as? String).orEmpty())
            }
          )
        }
      }
    }

    /** Recursively [flatten] the [Bolt.Messages] within `this`. */
    fun Bolt.Message.flatten(): List<Bolt.Message> =
      if (this is Bolt.Messages) messages.flatMap { it.flatten() } else listOf(this)

    /**
     * The [Bolt.Response] within this [Bolt.Message] that's *meaningful* for correlating a tracked
     * request, or `null` if none is present.
     *
     * > [io.github.cfraser.graphguard.plugin.Validator] handles an invalid [Bolt.Run] request by
     * > responding to its [Bolt.Pull]/[Bolt.Discard] with a [Bolt.Messages] including a
     * > [Bolt.Failure] and a [Bolt.Ignored]. [resolvable] returns the [Bolt.Failure] with the
     * > useful metadata, instead of the empty [Bolt.Ignored].
     */
    fun Bolt.Message.resolvable(): Bolt.Message? {
      val responses =
        flatten().filter { it is Bolt.Success || it is Bolt.Failure || it is Bolt.Ignored }
      return responses.firstOrNull { it !is Bolt.Ignored } ?: responses.firstOrNull()
    }

    /** Convert this [Bolt.Message] into a [JsonObject]. */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun Bolt.Message.toJsonObject(): JsonObject =
      when (this) {
        is Bolt.Hello ->
          buildJsonObject {
            put("type", Bolt.Hello::class.simpleName)
            put("extra", extra.toJsonObject())
          }
        Bolt.Goodbye -> buildJsonObject { put("type", Bolt.Goodbye::class.simpleName) }
        is Bolt.Logon ->
          buildJsonObject {
            put("type", Bolt.Logon::class.simpleName)
            put("auth", auth.toJsonObject())
          }
        Bolt.Logoff -> buildJsonObject { put("type", Bolt.Logoff::class.simpleName) }
        is Bolt.Begin ->
          buildJsonObject {
            put("type", Bolt.Begin::class.simpleName)
            put("extra", extra.toJsonObject())
          }
        Bolt.Commit -> buildJsonObject { put("type", Bolt.Commit::class.simpleName) }
        Bolt.Rollback -> buildJsonObject { put("type", Bolt.Rollback::class.simpleName) }
        is Bolt.Route ->
          buildJsonObject {
            put("type", Bolt.Route::class.simpleName)
            put("routing", routing.toJsonObject())
            put(
              "bookmarks",
              buildJsonArray { bookmarks.forEach { bookmark -> add(bookmark.toJsonElement()) } },
            )
            put("extra", extra.toJsonObject())
          }
        Bolt.Reset -> buildJsonObject { put("type", Bolt.Reset::class.simpleName) }
        is Bolt.Run ->
          buildJsonObject {
            put("type", Bolt.Run::class.simpleName)
            put("query", query)
            put("parameters", parameters.toJsonObject())
            put("extra", extra.toJsonObject())
          }
        is Bolt.Discard ->
          buildJsonObject {
            put("type", Bolt.Discard::class.simpleName)
            put("extra", extra.toJsonObject())
          }
        is Bolt.Pull ->
          buildJsonObject {
            put("type", Bolt.Pull::class.simpleName)
            put("extra", extra.toJsonObject())
          }
        is Bolt.Telemetry ->
          buildJsonObject {
            put("type", Bolt.Telemetry::class.simpleName)
            put("api", api)
          }
        is Bolt.Success ->
          buildJsonObject {
            put("type", Bolt.Success::class.simpleName)
            put("metadata", metadata.toJsonObject())
          }
        is Bolt.Record ->
          buildJsonObject {
            put("type", Bolt.Record::class.simpleName)
            put("data", buildJsonArray { data.forEach { any -> add(any.toJsonElement()) } })
          }
        Bolt.Ignored -> buildJsonObject { put("type", Bolt.Ignored::class.simpleName) }
        is Bolt.Failure ->
          buildJsonObject {
            put("type", Bolt.Failure::class.simpleName)
            put("metadata", metadata.toJsonObject())
          }
        is Bolt.Messages ->
          buildJsonObject {
            put("type", Bolt.Messages::class.simpleName)
            put(
              "messages",
              buildJsonArray { messages.forEach { message -> add(message.toJsonObject()) } },
            )
          }
      }

    /** Convert this [Map] into a [JsonObject]. */
    fun Map<String, Any?>.toJsonObject(): JsonObject = buildJsonObject {
      this@toJsonObject.forEach { (key, value) -> put(key, value.toJsonElement()) }
    }

    /** Convert [Any] to a [JsonElement]. */
    fun Any?.toJsonElement(): JsonElement =
      when (this) {
        null -> JsonNull
        is JsonElement -> this
        is Number -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is String -> JsonPrimitive(this)
        is Map<*, *> ->
          buildJsonObject {
            @Suppress("UNCHECKED_CAST")
            (this@toJsonElement as Map<String, Any?>).forEach { (key, value) ->
              put(key, value.toJsonElement())
            }
          }
        is List<*> ->
          buildJsonArray { this@toJsonElement.forEach { item -> add(item.toJsonElement()) } }
        else -> JsonPrimitive("$this")
      }
  }
}
