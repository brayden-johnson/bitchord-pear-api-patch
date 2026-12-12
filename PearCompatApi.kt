package com.music.bitchord.desktop

import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import io.ktor.websocket.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.prefs.Preferences
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.swing.JOptionPane

/**
 * A drop-in replica of Pear Desktop's "API Server" plugin (api/v1), so tools written against Pear
 * (stream overlays, Stream Deck plugins, bots) can drive BitChord unchanged.
 *
 * Kept in one file with a single call site in Main.kt so it rebases cleanly onto upstream releases.
 *
 * Configuration (environment variable or -D system property):
 *   BITCHORD_PEAR_API        / bitchord.pearapi.enabled  "0"/"false" disables (default on)
 *   BITCHORD_PEAR_API_HOST   / bitchord.pearapi.host     default 0.0.0.0 (Pear's default)
 *   BITCHORD_PEAR_API_PORT   / bitchord.pearapi.port     default 26538  (Pear's default)
 *   BITCHORD_PEAR_API_AUTH   / bitchord.pearapi.auth     AUTH_AT_FIRST (default) or NONE
 */
internal object PearCompatApi {
    private const val API = "/api/v1"
    private const val REPEAT_NONE = "NONE"
    private const val REPEAT_ALL = "ALL"
    private const val REPEAT_ONE = "ONE"

    private val json = Json { ignoreUnknownKeys = true }
    private val prefs: Preferences = Preferences.userRoot().node("com/music/bitchord/pearapi")
    private val sockets: MutableSet<DefaultWebSocketServerSession> = Collections.synchronizedSet(LinkedHashSet())

    @Volatile private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    @Volatile private var scope: CoroutineScope? = null
    private lateinit var service: DesktopPlaybackService
    private lateinit var persistence: DesktopPersistence

    /** Volume (0..1) from before the last mute, so toggle-mute can put it back. */
    @Volatile private var premuteVolume: Float? = null

    private fun setting(env: String, prop: String): String? =
        System.getProperty(prop)?.takeIf(String::isNotBlank) ?: System.getenv(env)?.takeIf(String::isNotBlank)

    private val enabled get() = setting("BITCHORD_PEAR_API", "bitchord.pearapi.enabled")
        ?.lowercase()?.let { it != "0" && it != "false" && it != "off" } ?: true
    private val host get() = setting("BITCHORD_PEAR_API_HOST", "bitchord.pearapi.host") ?: "0.0.0.0"
    private val port get() = setting("BITCHORD_PEAR_API_PORT", "bitchord.pearapi.port")?.toIntOrNull() ?: 26538
    private val authNone get() = setting("BITCHORD_PEAR_API_AUTH", "bitchord.pearapi.auth")?.uppercase() == "NONE"

    // ---------------------------------------------------------------- lifecycle

    fun start(service: DesktopPlaybackService, persistence: DesktopPersistence) {
        if (!enabled || server != null) return
        this.service = service
        this.persistence = persistence
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        runCatching {
            server = embeddedServer(CIO, host = host, port = port) { module() }.also { it.start(wait = false) }
            DesktopTrackLog.log("pear-api: listening on $host:$port (auth=${if (authNone) "NONE" else "AUTH_AT_FIRST"})")
            newScope.launch { broadcastLoop() }
        }.onFailure {
            DesktopTrackLog.log("pear-api: failed to start on $host:$port: ${it.message}")
            stop()
        }
        Runtime.getRuntime().addShutdownHook(Thread { stop() })
    }

    fun stop() {
        runCatching { server?.stop(200, 1000) }
        server = null
        scope?.cancel()
        scope = null
    }

    // ---------------------------------------------------------------- server

    private fun io.ktor.server.application.Application.module() {
        install(WebSockets)
        // Pear runs hono/cors() plus the private-network header for browser remotes.
        intercept(ApplicationCallPipeline.Plugins) {
            call.response.header("Access-Control-Allow-Origin", "*")
            call.response.header("Access-Control-Allow-Private-Network", "true")
            if (call.request.httpMethod == HttpMethod.Options) {
                call.response.header("Access-Control-Allow-Methods", "GET,HEAD,PUT,POST,DELETE,PATCH")
                call.response.header("Access-Control-Allow-Headers", "Authorization,Content-Type")
                call.respond(HttpStatusCode.NoContent)
                finish()
            }
        }
        routing {
            post("/auth/{id}") { handleAuth() }

            webSocket("$API/ws") { handleSocket(this) }

            route(API) {
                post("/previous") { guarded { onUi { service.previous() } } }
                post("/next") { guarded { onUi { service.next() } } }
                post("/play") { guarded { onUi { service.play() } } }
                post("/pause") { guarded { onUi { service.pause() } } }
                post("/toggle-play") { guarded { onUi { service.togglePlayPause() } } }

                get("/like-state") { guarded { ok(buildJsonObject { put("state", likeState()?.let(::JsonPrimitive) ?: JsonNull) }) } }
                post("/like") { guarded { toggleRating(LikeStatus.LIKE) } }
                post("/dislike") { guarded { toggleRating(LikeStatus.DISLIKE) } }

                post("/seek-to") { guarded { body -> val s = body.num("seconds") ?: return@guarded bad(); onUi { service.seek((s * 1000).toLong()) } } }
                post("/go-back") { guarded { body -> val s = body.num("seconds") ?: return@guarded bad(); onUi { service.seek((positionMs() - (s * 1000).toLong()).coerceAtLeast(0L)) } } }
                post("/go-forward") { guarded { body -> val s = body.num("seconds") ?: return@guarded bad(); onUi { service.seek(positionMs() + (s * 1000).toLong()) } } }

                get("/shuffle") { guarded { ok(buildJsonObject { put("state", service.shuffleState.value) }) } }
                post("/shuffle") { guarded { onUi { service.shuffle(!service.shuffleState.value) } } }
                get("/repeat-mode") { guarded { ok(buildJsonObject { put("mode", repeatMode()) }) } }
                post("/switch-repeat") { guarded { body ->
                    val n = body.num("iteration")?.toInt() ?: return@guarded bad()
                    val steps = Math.floorMod(n, 3)
                    if (steps > 0) onUi { service.loopStatus(loopStatusAfter(steps)) }
                } }

                post("/volume") { guarded { body ->
                    val v = body.num("volume") ?: return@guarded bad()
                    onUi { premuteVolume = null; service.volume((v / 100.0).coerceIn(0.0, 1.0)) }
                } }
                get("/volume") { guarded { ok(volumeJson()) } }
                post("/toggle-mute") { guarded { onUi { toggleMute() } } }

                // BitChord has no single fullscreen toggle worth driving remotely; accepted and ignored.
                post("/fullscreen") { guarded { } }
                get("/fullscreen") { guarded { ok(buildJsonObject { put("state", false) }) } }

                get("/song") { guarded { songInfo()?.let { ok(it) } ?: noContent() } }
                get("/song-info") { guarded { songInfo()?.let { ok(it) } ?: noContent() } }

                get("/queue") { guarded { ok(queueJson()) } }
                get("/queue-info") { guarded { ok(queueJson()) } }
                get("/queue/next") { guarded { nextSongJson()?.let { ok(it) } ?: noContent() } }
                post("/queue") { guarded { body ->
                    val videoId = body.str("videoId") ?: return@guarded bad()
                    val playNext = body.str("insertPosition") == "INSERT_AFTER_CURRENT_VIDEO"
                    addToQueue(videoId, playNext)
                } }
                patch("/queue/{index}") { guarded { body ->
                    val from = call.parameters["index"]?.toIntOrNull() ?: return@guarded bad()
                    val to = body.num("toIndex")?.toInt() ?: return@guarded bad()
                    editQueue { it.move(from, to) }
                } }
                delete("/queue/{index}") { guarded {
                    val at = call.parameters["index"]?.toIntOrNull() ?: return@guarded bad()
                    editQueue { it.removeAt(at) }
                } }
                patch("/queue") { guarded { body ->
                    val index = body.num("index")?.toInt() ?: return@guarded bad()
                    setQueueIndex(index)
                } }
                delete("/queue") { guarded { editQueue { q -> q.current?.let { DesktopQueue.of(it) } ?: DesktopQueue() } } }

                post("/search") { guarded { body ->
                    val query = body.str("query") ?: return@guarded bad()
                    val continuation = body.str("continuation")
                    val result = withContext(Dispatchers.IO) {
                        if (continuation != null) Innertube.searchContinuation(continuation)
                        else Innertube.search(query, body.str("params"))
                    }
                    ok(result)
                } }
            }
        }
    }

    // ---------------------------------------------------------------- request helpers

    private class Halt : RuntimeException(null, null, false, false)

    /**
     * Runs [block] for an authorised caller and answers 204 unless the block already responded —
     * which is what every Pear write endpoint returns.
     */
    private suspend fun RoutingContext.guarded(block: suspend RoutingContext.(JsonObject) -> Unit) {
        if (!authorized(call)) {
            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized)
            return
        }
        val body = runCatching {
            call.receiveText().takeIf(String::isNotBlank)?.let { json.parseToJsonElement(it).jsonObject }
        }.getOrNull() ?: JsonObject(emptyMap())
        try {
            block(body)
        } catch (_: Halt) {
            return
        } catch (e: Exception) {
            DesktopTrackLog.log("pear-api: ${call.request.httpMethod.value} ${call.request.local.uri} failed: ${e.message}")
            if (!call.response.isCommitted) call.respondText(e.message ?: "error", status = HttpStatusCode.InternalServerError)
            return
        }
        if (!call.response.isCommitted) call.respond(HttpStatusCode.NoContent)
    }

    private val jsonUtf8 = ContentType.Application.Json.withCharset(Charsets.UTF_8)

    private suspend fun RoutingContext.ok(body: JsonElement) =
        call.respondText(body.toString(), jsonUtf8, HttpStatusCode.OK)

    private suspend fun RoutingContext.noContent() = call.respond(HttpStatusCode.NoContent)

    private suspend fun RoutingContext.bad(): Nothing {
        call.respondText("Bad Request", status = HttpStatusCode.BadRequest)
        throw Halt()
    }

    private fun JsonObject.num(key: String): Double? = (get(key) as? JsonPrimitive)?.doubleOrNull
    private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

    /** Playback and queue state belongs to the AWT thread, as for MPRIS / SMTC callbacks. */
    private suspend fun <T> onUi(block: () -> T): T = withContext(Dispatchers.Swing) { block() }

    // ---------------------------------------------------------------- auth (Pear's JWT scheme)

    private val secret: String
        get() = prefs.get("secret", null) ?: ByteArray(32).also(SecureRandom()::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
            .also { prefs.put("secret", it); prefs.flush() }

    private fun authorizedClients(): Set<String> =
        prefs.get("authorizedClients", "").split('\n').filter(String::isNotBlank).toSet()

    private fun addAuthorizedClient(id: String) {
        prefs.put("authorizedClients", (authorizedClients() + id).joinToString("\n"))
        prefs.flush()
    }

    private suspend fun RoutingContext.handleAuth() {
        val id = call.parameters["id"].orEmpty()
        if (id.isBlank()) return call.respond(HttpStatusCode.BadRequest)
        if (!authNone && id !in authorizedClients()) {
            val origin = call.request.origin.remoteHost
            val allowed = withContext(Dispatchers.Swing) {
                JOptionPane.showOptionDialog(
                    null,
                    "\"$id\" ($origin) wants to control BitChord through the Pear-compatible API.",
                    "BitChord API access request",
                    JOptionPane.DEFAULT_OPTION,
                    JOptionPane.QUESTION_MESSAGE,
                    null,
                    arrayOf("Allow", "Deny"),
                    "Deny",
                ) == 0
            }
            if (!allowed) return call.respond(HttpStatusCode.Forbidden)
        }
        if (id !in authorizedClients()) addAuthorizedClient(id)
        val token = signJwt(id)
        call.respondText(buildJsonObject { put("accessToken", token) }.toString(), jsonUtf8)
    }

    private fun authorized(call: ApplicationCall): Boolean {
        if (authNone) return true
        val token = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim() ?: return false
        return verifyJwt(token)
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun hmac(data: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
            .doFinal(data.toByteArray())

    private fun signJwt(id: String): String {
        val header = b64("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = b64(buildJsonObject { put("id", id); put("iat", System.currentTimeMillis() / 1000) }.toString().toByteArray())
        return "$header.$payload.${b64(hmac("$header.$payload"))}"
    }

    private fun verifyJwt(token: String): Boolean {
        val parts = token.split('.')
        if (parts.size != 3) return false
        val expected = b64(hmac("${parts[0]}.${parts[1]}"))
        if (!MessageDigest.isEqual(expected.toByteArray(), parts[2].toByteArray())) return false
        val id = runCatching {
            json.parseToJsonElement(String(Base64.getUrlDecoder().decode(parts[1]))).jsonObject["id"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: return false
        return id in authorizedClients()
    }

    // ---------------------------------------------------------------- state readers

    private fun currentSong(): Song? {
        val engine = service.engine.state.value
        return engine.song ?: service.selectedSong.value ?: service.liveQueue.value.current
    }

    private fun positionMs(): Long {
        val s = service.engine.state.value
        if (s.isPlaying && !s.isLoading && !s.awaitingAudio && s.positionSampledAtNanos > 0L) {
            val est = s.positionMs + ((System.nanoTime() - s.positionSampledAtNanos) / 1_000_000L).coerceAtLeast(0L)
            return if (s.durationMs > 0L) est.coerceAtMost(s.durationMs) else est
        }
        return s.positionMs.coerceAtLeast(0L)
    }

    private fun durationSeconds(song: Song): Long {
        val engine = service.engine.state.value
        if (engine.song?.videoId == song.videoId && engine.durationMs > 0L) return engine.durationMs / 1000L
        return parseDuration(song.durationText) ?: 0L
    }

    private fun parseDuration(text: String?): Long? {
        val parts = text?.trim()?.split(':')?.mapNotNull(String::toLongOrNull) ?: return null
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun isPlaying() = service.engine.playingOrStarting

    private fun volumePercent(): Int = (DesktopPlayerHost.volumeLevel.value.coerceIn(0f, 1f) * 100f).toInt()

    private fun isMuted() = premuteVolume != null || DesktopPlayerHost.volumeLevel.value <= 0f

    private fun volumeJson() = buildJsonObject { put("state", volumePercent()); put("isMuted", isMuted()) }

    private fun repeatMode(): String = when (service.repeatState.value.uppercase()) {
        "ONE" -> REPEAT_ONE
        "ALL" -> REPEAT_ALL
        else -> REPEAT_NONE
    }

    /**
     * Where [steps] presses of YouTube Music's repeat button (NONE -> ALL -> ONE -> NONE) land,
     * as the MPRIS loop status the service takes. Worked out in one go: the window mirrors its
     * repeat mode back into the service only after it recomposes.
     */
    private fun loopStatusAfter(steps: Int): String {
        val cycle = listOf(REPEAT_NONE, REPEAT_ALL, REPEAT_ONE)
        return when (cycle[(cycle.indexOf(repeatMode()) + steps) % 3]) {
            REPEAT_ALL -> "Playlist"
            REPEAT_ONE -> "Track"
            else -> "None"
        }
    }

    private fun likeState(): String? {
        val id = currentSong()?.videoId ?: return null
        return when (id) {
            in persistence.likedIds() -> "LIKE"
            in persistence.dislikedIds() -> "DISLIKE"
            else -> "INDIFFERENT"
        }
    }

    /** Pear's SongInfo, minus the NativeImage it strips before answering. */
    private fun songInfo(): JsonObject? {
        val song = currentSong() ?: return null
        return buildJsonObject {
            put("title", song.title)
            put("artist", song.artist)
            put("views", 0)
            put("imageSrc", song.thumbnailUrl?.let(::JsonPrimitive) ?: JsonNull)
            put("isPaused", !isPlaying())
            put("songDuration", durationSeconds(song))
            put("elapsedSeconds", positionMs() / 1000L)
            put("url", "https://music.youtube.com/watch?v=${song.videoId}")
            put("album", song.albumName?.let(::JsonPrimitive) ?: JsonNull)
            put("videoId", song.videoId)
            song.playbackSourceId?.takeIf { it.startsWith("VL") || it.startsWith("PL") || it.startsWith("RD") || it.startsWith("OLAK") }
                ?.let { put("playlistId", it.removePrefix("VL")) }
            put("mediaType", if (song.isVideo) "ORIGINAL_MUSIC_VIDEO" else "AUDIO")
        }
    }

    private fun text(value: String) = buildJsonObject { putJsonArray("runs") { addJsonObject { put("text", value) } } }

    private fun thumbnails(url: String?) = buildJsonObject {
        putJsonArray("thumbnails") { url?.let { addJsonObject { put("url", it); put("width", 544); put("height", 544) } } }
    }

    /** A queue row in the shape YouTube Music's own queue renders, which is what Pear hands out. */
    private fun queueItem(song: Song, selected: Boolean) = buildJsonObject {
        putJsonObject("playlistPanelVideoRenderer") {
            put("title", text(song.title))
            put("longBylineText", text(listOfNotNull(song.artist, song.albumName).joinToString(" • ")))
            put("shortBylineText", text(song.artist))
            put("thumbnail", thumbnails(song.thumbnailUrl))
            song.durationText?.let { put("lengthText", text(it)) }
            put("videoId", song.videoId)
            put("selected", selected)
            putJsonObject("navigationEndpoint") { putJsonObject("watchEndpoint") { put("videoId", song.videoId) } }
        }
    }

    private fun queueJson(): JsonObject {
        val q = service.liveQueue.value
        return buildJsonObject {
            put("items", buildJsonArray { q.songs.forEachIndexed { i, s -> add(queueItem(s, i == q.index)) } })
            put("autoPlaying", q.current?.fromAutoplay ?: false)
            put("continuation", JsonNull)
        }
    }

    private fun nextSongJson(): JsonObject? {
        val q = service.liveQueue.value
        val next = q.songs.getOrNull(q.index + 1) ?: return null
        val r = queueItem(next, false)["playlistPanelVideoRenderer"]!!.jsonObject
        return buildJsonObject {
            put("title", next.title)
            put("videoId", next.videoId)
            put("thumbnail", r["thumbnail"]!!)
            r["lengthText"]?.let { put("lengthText", it) }
            put("shortBylineText", r["shortBylineText"]!!)
        }
    }

    // ---------------------------------------------------------------- mutations

    private fun toggleMute() {
        val restore = premuteVolume
        if (restore != null) {
            premuteVolume = null
            service.volume(restore.toDouble())
        } else {
            premuteVolume = DesktopPlayerHost.volumeLevel.value.takeIf { it > 0f } ?: 1f
            service.volume(0.0)
        }
    }

    /**
     * Pear clicks the like button, which toggles. The rating goes to the account and the saved set;
     * the open window's heart only catches up on its next library sync (it keeps its own copy).
     */
    private suspend fun toggleRating(target: LikeStatus) {
        val song = currentSong() ?: return
        val liked = persistence.likedIds()
        val disliked = persistence.dislikedIds()
        val already = if (target == LikeStatus.LIKE) song.videoId in liked else song.videoId in disliked
        val status = if (already) LikeStatus.INDIFFERENT else target
        persistence.saveLikedIds(if (status == LikeStatus.LIKE) liked + song.videoId else liked - song.videoId)
        persistence.saveDislikedIds(if (status == LikeStatus.DISLIKE) disliked + song.videoId else disliked - song.videoId)
        withContext(Dispatchers.IO) { DesktopSearchClient.rate(song.videoId, status) }
            .onFailure { DesktopTrackLog.log("pear-api: rating ${song.videoId} failed: ${it.message}") }
    }

    private fun queueLocked() = DesktopListenTogether.state.value.controlsLocked

    /** Edits the shared queue the window renders from, then saves it as the window's own edits do. */
    private suspend fun editQueue(edit: (DesktopQueue) -> DesktopQueue) = onUi {
        val run = {
            if (!queueLocked()) {
                val before = service.liveQueue.value
                val after = edit(before)
                if (after !== before) {
                    service.liveQueue.value = after
                    if (!DesktopListenTogether.state.value.inParty) persistence.saveQueue(after.songs, after.index)
                    DesktopConnectHost.onPlaybackChanged()
                }
            }
        }
        if (!service.deferUntilRestored(run)) run()
    }

    private suspend fun addToQueue(videoId: String, playNext: Boolean) {
        val song = withContext(Dispatchers.IO) { DesktopSearchClient.trackLinks(videoId) }.getOrNull()
            ?: Song(videoId = videoId, title = videoId, artist = "", thumbnailUrl = null)
        val radio = service.liveQueue.value.current?.radioName
        editQueue { q ->
            if (q.songs.isEmpty()) DesktopQueue.of(song) else q.enqueue(song.copy(radioName = radio), playNext)
        }
    }

    private suspend fun setQueueIndex(index: Int) {
        val target = service.liveQueue.value.songs.getOrNull(index) ?: return
        onUi { service.jumpToRemote(target.videoId, index, 0L, true) }
    }

    // ---------------------------------------------------------------- websocket

    private suspend fun handleSocket(session: DefaultWebSocketServerSession) {
        if (!authNone) {
            val token = session.call.request.queryParameters["token"]
            if (token == null || !verifyJwt(token)) {
                session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                return
            }
        }
        sockets += session
        try {
            session.send(playerState("PLAYER_INFO").toString())
            // Pear's socket is push-only: drain whatever the client sends until it hangs up.
            for (frame in session.incoming) Unit
        } finally {
            sockets -= session
        }
    }

    private fun playerState(type: String) = buildJsonObject {
        put("type", type)
        put("song", songInfo() ?: JsonNull)
        put("isPlaying", isPlaying())
        put("muted", isMuted())
        put("position", positionMs() / 1000L)
        put("volume", volumePercent())
        put("repeat", repeatMode())
        put("shuffle", service.shuffleState.value)
    }

    private suspend fun broadcast(message: JsonObject) {
        val text = message.toString()
        val targets = synchronized(sockets) { sockets.toList() }
        targets.forEach { runCatching { it.send(text) } }
    }

    /** Polls playback state and emits Pear's change events — the same events, roughly the same cadence. */
    private suspend fun CoroutineScope.broadcastLoop() {
        var lastVideo: String? = null
        var lastPlaying: Boolean? = null
        var lastSecond = -1L
        var lastVolume = -1
        var lastMuted: Boolean? = null
        var lastRepeat: String? = null
        var lastShuffle: Boolean? = null
        while (isActive) {
            delay(250)
            if (sockets.isEmpty()) { lastVideo = null; continue }
            runCatching {
                val video = currentSong()?.videoId
                val playing = isPlaying()
                val second = positionMs() / 1000L
                if (video != lastVideo) {
                    broadcast(buildJsonObject { put("type", "VIDEO_CHANGED"); put("song", songInfo() ?: JsonNull); put("position", 0) })
                } else if (playing != lastPlaying) {
                    broadcast(buildJsonObject { put("type", "PLAYER_STATE_CHANGED"); put("isPlaying", playing); put("position", second) })
                } else if (second != lastSecond) {
                    broadcast(buildJsonObject { put("type", "POSITION_CHANGED"); put("position", second) })
                }
                val volume = volumePercent()
                val muted = isMuted()
                if (lastVolume >= 0 && (volume != lastVolume || muted != lastMuted)) {
                    broadcast(buildJsonObject { put("type", "VOLUME_CHANGED"); put("volume", volume); put("muted", muted) })
                }
                val repeat = repeatMode()
                if (lastRepeat != null && repeat != lastRepeat) broadcast(buildJsonObject { put("type", "REPEAT_CHANGED"); put("repeat", repeat) })
                val shuffle = service.shuffleState.value
                if (lastShuffle != null && shuffle != lastShuffle) broadcast(buildJsonObject { put("type", "SHUFFLE_CHANGED"); put("shuffle", shuffle) })
                lastVideo = video; lastPlaying = playing; lastSecond = second
                lastVolume = volume; lastMuted = muted; lastRepeat = repeat; lastShuffle = shuffle
            }
        }
    }
}
