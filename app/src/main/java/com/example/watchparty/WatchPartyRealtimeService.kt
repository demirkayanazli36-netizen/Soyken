package com.example.watchparty

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.tasks.await
import java.net.URI

/**
 * Typed cancellation exception emitted when Firebase RTDB revokes read access on an active
 * room node (e.g., when a host closes the room and removes `members/{uid}` milliseconds before
 * the Firestore `status = CLOSED` snapshot arrives).
 */
class WatchPartyRealtimePermissionRevokedException(
    val roomId: String,
    val node: String,
    detail: String
) : Exception("RTDB permission revoked for room=$roomId node=$node: $detail")

/**
 * Firebase Realtime Database service for low-latency Watch Party synchronization & presence.
 *
 * Security & Configuration invariants:
 * - NEVER guesses or fabricates an RTDB URL. Resolves strictly from `BuildConfig.WATCH_PARTY_RTDB_URL`
 *   or `FirebaseApp.options.databaseUrl` (populated after RTDB is enabled in Firebase Console).
 * - Client NEVER writes to `playbackState`, `synchronizationEvents`, or `members` — those nodes are
 *   strictly server-owned (Admin SDK in Cloud Functions).
 * - Client ONLY writes its own `presence/{uid}` and `connectionStatus/{uid}` after membership is
 *   mirrored at `watch_party_rtdb/rooms/{roomId}/members/{uid} = true`, with `onDisconnect()` cleanup.
 */
class WatchPartyRealtimeService(context: Context) {

    private val appContext = context.applicationContext

    private val resolvedDatabaseUrl: String? by lazy {
        val optionsUrl = runCatching {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext)
            }
            FirebaseApp.getInstance().options.databaseUrl
        }.getOrNull()
        resolveRealtimeDatabaseUrl(
            buildConfigUrl = BuildConfig.WATCH_PARTY_RTDB_URL,
            firebaseOptionsUrl = optionsUrl
        )
    }

    private val database: FirebaseDatabase? by lazy {
        val url = resolvedDatabaseUrl ?: return@lazy null
        runCatching {
            FirebaseDatabase.getInstance(url)
        }.onFailure { err ->
            Log.e(TAG, "Failed to initialize FirebaseDatabase for configured URL", err)
        }.getOrNull()
    }

    fun isRealtimeDatabaseConfigured(): Boolean = database != null

    fun configuredUrlOrNull(): String? = resolvedDatabaseUrl

    private fun roomRootRef(roomId: String): DatabaseReference? {
        val db = database ?: return null
        if (roomId.isBlank()) return null
        return db.reference
            .child(WatchPartyConfig.RTDB_ROOT)
            .child(WatchPartyConfig.RTDB_ROOMS)
            .child(roomId)
    }

    fun observeServerTimeOffsetMs(): Flow<Long> {
        val db = database ?: return flowOf(0L)
        return callbackFlow {
            val offsetRef = db.getReference(".info/serverTimeOffset")
            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    val offset = (snapshot.value as? Number)?.toLong() ?: 0L
                    trySend(offset)
                }

                override fun onCancelled(error: DatabaseError) {
                    Log.w(TAG, "serverTimeOffset listener cancelled: ${error.message}")
                }
            }
            offsetRef.addValueEventListener(listener)
            awaitClose { offsetRef.removeEventListener(listener) }
        }
    }

    fun observePlaybackState(roomId: String): Flow<WatchPartyPlaybackState?> {
        val playbackRef = roomRootRef(roomId)?.child(WatchPartyConfig.RTDB_NODE_PLAYBACK_STATE)
            ?: return flowOf(null)

        return callbackFlow {
            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    if (!snapshot.exists()) {
                        trySend(null)
                        return
                    }
                    trySend(parsePlaybackState(roomId, snapshot))
                }

                override fun onCancelled(error: DatabaseError) {
                    if (error.code == DatabaseError.PERMISSION_DENIED) {
                        Log.i(TAG, "playbackState listener permission revoked for room=$roomId: ${error.message}")
                        close(
                            WatchPartyRealtimePermissionRevokedException(
                                roomId = roomId,
                                node = WatchPartyConfig.RTDB_NODE_PLAYBACK_STATE,
                                detail = error.message
                            )
                        )
                    } else {
                        Log.e(TAG, "playbackState listener cancelled for room=$roomId: ${error.message}")
                        close(error.toException())
                    }
                }
            }
            playbackRef.addValueEventListener(listener)
            awaitClose { playbackRef.removeEventListener(listener) }
        }
    }

    fun observeLatestSyncEvent(roomId: String): Flow<WatchPartySyncEvent?> {
        val eventsQuery = roomRootRef(roomId)
            ?.child(WatchPartyConfig.RTDB_NODE_SYNC_EVENTS)
            ?.orderByChild("commandSequence")
            ?.limitToLast(1)
            ?: return flowOf(null)

        return callbackFlow {
            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    val latestChild = snapshot.children.lastOrNull()
                    if (latestChild == null) {
                        trySend(null)
                        return
                    }
                    trySend(parseSyncEvent(roomId, latestChild))
                }

                override fun onCancelled(error: DatabaseError) {
                    Log.w(TAG, "synchronizationEvents listener cancelled for room=$roomId: ${error.message}")
                }
            }
            eventsQuery.addValueEventListener(listener)
            awaitClose { eventsQuery.removeEventListener(listener) }
        }
    }

    fun observePresence(roomId: String): Flow<Map<String, WatchPartyPresenceEntry>> {
        val presenceRef = roomRootRef(roomId)?.child(WatchPartyConfig.RTDB_NODE_PRESENCE)
            ?: return flowOf(emptyMap())

        return callbackFlow {
            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    val map = LinkedHashMap<String, WatchPartyPresenceEntry>()
                    snapshot.children.forEach { child ->
                        val uid = child.key ?: return@forEach
                        val online = child.child("online").getValue(Boolean::class.java) ?: false
                        val connectedAt = (child.child("connectedAt").value as? Number)?.toLong() ?: 0L
                        val lastSeenAt = (child.child("lastSeenAt").value as? Number)?.toLong() ?: 0L
                        val connState = child.child("connectionState")
                            .getValue(String::class.java)
                            .orEmpty()
                            .ifBlank { if (online) "ONLINE" else "OFFLINE" }
                        map[uid] = WatchPartyPresenceEntry(
                            uid = uid,
                            online = online,
                            connectedAt = connectedAt,
                            lastSeenAt = lastSeenAt,
                            connectionState = connState
                        )
                    }
                    trySend(map)
                }

                override fun onCancelled(error: DatabaseError) {
                    Log.w(TAG, "presence listener cancelled for room=$roomId: ${error.message}")
                }
            }
            presenceRef.addValueEventListener(listener)
            awaitClose { presenceRef.removeEventListener(listener) }
        }
    }

    /**
     * Observes `.info/connected` and registers self-only presence + `onDisconnect()` cleanup
     * under `presence/{uid}` and `connectionStatus/{uid}` on every connect/reconnect cycle.
     */
    fun attachSelfPresence(roomId: String, uid: String): Flow<WatchPartyConnectionState> {
        val db = database ?: return flowOf(WatchPartyConnectionState.DISCONNECTED)
        val roomRoot = roomRootRef(roomId) ?: return flowOf(WatchPartyConnectionState.DISCONNECTED)
        if (uid.isBlank()) return flowOf(WatchPartyConnectionState.DISCONNECTED)

        val myPresenceRef = roomRoot.child(WatchPartyConfig.RTDB_NODE_PRESENCE).child(uid)
        val myConnRef = roomRoot.child(WatchPartyConfig.RTDB_NODE_CONNECTION_STATUS).child(uid)
        val connectedInfoRef = db.getReference(".info/connected")

        return callbackFlow {
            var hasConnectedOnce = false
            trySend(WatchPartyConnectionState.CONNECTING)

            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    val isConnected = snapshot.getValue(Boolean::class.java) ?: false
                    if (isConnected) {
                        hasConnectedOnce = true
                        val offlinePresence = mapOf<String, Any>(
                            "online" to false,
                            "lastSeenAt" to ServerValue.TIMESTAMP,
                            "connectionState" to "OFFLINE"
                        )
                        val offlineConn = mapOf<String, Any>(
                            "state" to "OFFLINE",
                            "updatedAt" to ServerValue.TIMESTAMP
                        )
                        val onlinePresence = mapOf<String, Any>(
                            "online" to true,
                            "connectedAt" to ServerValue.TIMESTAMP,
                            "lastSeenAt" to ServerValue.TIMESTAMP,
                            "connectionState" to "ONLINE"
                        )
                        val onlineConn = mapOf<String, Any>(
                            "state" to "ONLINE",
                            "updatedAt" to ServerValue.TIMESTAMP
                        )

                        myPresenceRef.onDisconnect().updateChildren(offlinePresence)
                            .addOnFailureListener { err ->
                                Log.w(TAG, "presence onDisconnect registration failed for room=$roomId: ${err.message}")
                            }
                        myConnRef.onDisconnect().setValue(offlineConn)
                            .addOnFailureListener { err ->
                                Log.w(TAG, "connectionStatus onDisconnect registration failed for room=$roomId: ${err.message}")
                            }
                        myPresenceRef.setValue(onlinePresence)
                            .addOnFailureListener { err ->
                                Log.w(TAG, "presence online write failed for room=$roomId: ${err.message}")
                            }
                        myConnRef.setValue(onlineConn)
                            .addOnFailureListener { err ->
                                Log.w(TAG, "connectionStatus online write failed for room=$roomId: ${err.message}")
                            }

                        trySend(WatchPartyConnectionState.CONNECTED)
                    } else {
                        trySend(
                            if (hasConnectedOnce) {
                                WatchPartyConnectionState.RECONNECTING
                            } else {
                                WatchPartyConnectionState.CONNECTING
                            }
                        )
                    }
                }

                override fun onCancelled(error: DatabaseError) {
                    Log.w(TAG, ".info/connected listener cancelled: ${error.message}")
                    trySend(WatchPartyConnectionState.DISCONNECTED)
                }
            }

            connectedInfoRef.addValueEventListener(listener)
            awaitClose {
                connectedInfoRef.removeEventListener(listener)
            }
        }
    }

    /**
     * Explicitly marks the user offline before leaving a room and cancels pending `onDisconnect`
     * hooks. Best-effort and non-throwing (rethrows [CancellationException]).
     */
    suspend fun detachSelfPresence(roomId: String, uid: String) {
        val roomRoot = roomRootRef(roomId) ?: return
        if (uid.isBlank()) return

        val myPresenceRef = roomRoot.child(WatchPartyConfig.RTDB_NODE_PRESENCE).child(uid)
        val myConnRef = roomRoot.child(WatchPartyConfig.RTDB_NODE_CONNECTION_STATUS).child(uid)

        try {
            myPresenceRef.onDisconnect().cancel().await()
            myConnRef.onDisconnect().cancel().await()
            myPresenceRef.updateChildren(
                mapOf<String, Any>(
                    "online" to false,
                    "lastSeenAt" to ServerValue.TIMESTAMP,
                    "connectionState" to "OFFLINE"
                )
            ).await()
            myConnRef.setValue(
                mapOf<String, Any>(
                    "state" to "OFFLINE",
                    "updatedAt" to ServerValue.TIMESTAMP
                )
            ).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Best-effort detachSelfPresence failed for room=$roomId: ${e.message}")
        }
    }

    private fun parsePlaybackState(roomId: String, snapshot: DataSnapshot): WatchPartyPlaybackState {
        return WatchPartyPlaybackState(
            roomId = snapshot.child("roomId").getValue(String::class.java).orEmpty().ifBlank { roomId },
            contentId = snapshot.child("contentId").getValue(String::class.java).orEmpty(),
            contentType = WatchPartyContentType.fromWire(
                snapshot.child("contentType").getValue(String::class.java)
            ),
            playbackPosition = (snapshot.child("playbackPosition").value as? Number)?.toLong() ?: 0L,
            isPlaying = snapshot.child("isPlaying").getValue(Boolean::class.java) ?: false,
            playbackSpeed = WatchPartySyncEngine.clampPlaybackSpeed(
                (snapshot.child("playbackSpeed").value as? Number)?.toFloat() ?: 1.0f
            ),
            serverTimestamp = (snapshot.child("serverTimestamp").value as? Number)?.toLong() ?: 0L,
            liveOffset = (snapshot.child("liveOffset").value as? Number)?.toLong() ?: 0L,
            commandSequence = (snapshot.child("commandSequence").value as? Number)?.toLong() ?: 0L,
            hostId = snapshot.child("hostId").getValue(String::class.java).orEmpty(),
            action = WatchPartyPlaybackAction.fromWire(
                snapshot.child("action").getValue(String::class.java)
            ),
            contentTitle = snapshot.child("contentTitle").getValue(String::class.java).orEmpty(),
            normalizedTitle = snapshot.child("normalizedTitle").getValue(String::class.java).orEmpty(),
            tvgId = snapshot.child("tvgId").getValue(String::class.java).orEmpty(),
            categoryHint = snapshot.child("categoryHint").getValue(String::class.java).orEmpty()
        )
    }

    private fun parseSyncEvent(roomId: String, snapshot: DataSnapshot): WatchPartySyncEvent {
        return WatchPartySyncEvent(
            eventId = snapshot.key.orEmpty(),
            roomId = snapshot.child("roomId").getValue(String::class.java).orEmpty().ifBlank { roomId },
            action = WatchPartyPlaybackAction.fromWire(
                snapshot.child("action").getValue(String::class.java)
            ),
            commandSequence = (snapshot.child("commandSequence").value as? Number)?.toLong() ?: 0L,
            actorUid = snapshot.child("actorUid").getValue(String::class.java).orEmpty(),
            targetPositionMs = (snapshot.child("targetPositionMs").value as? Number)?.toLong() ?: 0L,
            liveOffsetMs = (snapshot.child("liveOffsetMs").value as? Number)?.toLong() ?: 0L,
            playbackSpeed = WatchPartySyncEngine.clampPlaybackSpeed(
                (snapshot.child("playbackSpeed").value as? Number)?.toFloat() ?: 1.0f
            ),
            contentId = snapshot.child("contentId").getValue(String::class.java).orEmpty(),
            contentTitle = snapshot.child("contentTitle").getValue(String::class.java).orEmpty(),
            serverTimestamp = (snapshot.child("serverTimestamp").value as? Number)?.toLong() ?: 0L
        )
    }

    companion object {
        private const val TAG = "WatchPartyRealtime"

        /**
         * Pure-Kotlin RTDB URL resolver that validates candidate URLs and NEVER fabricates
         * a fallback URL when Firebase Realtime Database is not provisioned.
         */
        fun resolveRealtimeDatabaseUrl(
            buildConfigUrl: String?,
            firebaseOptionsUrl: String?
        ): String? {
            val candidates = listOfNotNull(
                buildConfigUrl?.trim()?.takeIf { it.isNotEmpty() },
                firebaseOptionsUrl?.trim()?.takeIf { it.isNotEmpty() }
            )
            for (candidate in candidates) {
                if (isValidHttpsRtdbUrl(candidate)) {
                    return candidate.trimEnd('/')
                }
            }
            return null
        }

        internal fun isValidHttpsRtdbUrl(url: String): Boolean {
            return runCatching {
                val uri = URI(url)
                val schemeOk = uri.scheme.equals("https", ignoreCase = true)
                val host = uri.host?.lowercase().orEmpty()
                val hostOk = host.endsWith(".firebaseio.com") || host.endsWith(".firebasedatabase.app")
                schemeOk && hostOk && host.length > ".firebaseio.com".length
            }.getOrDefault(false)
        }
    }
}
