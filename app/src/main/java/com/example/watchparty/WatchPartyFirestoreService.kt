package com.example.watchparty

import android.content.Context
import android.util.Log
import com.example.R
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf

/**
 * Typed cancellation exception emitted when Firestore security rules revoke read access on a
 * Watch Party room (e.g., when the host closes the room and `status` transitions to `CLOSING`/`CLOSED`
 * or a member leaves).
 */
class WatchPartyFirestorePermissionRevokedException(
    val roomId: String,
    val stream: String = "room",
    detail: String = "PERMISSION_DENIED"
) : Exception("Firestore permission revoked for stream=$stream: $detail")

/**
 * Privacy-preserving classification helper for Firestore listener errors in Watch Party.
 * NEVER logs email, UID, tokens, stream URLs, or IPTV credentials.
 */
internal sealed class WatchPartyFirestoreErrorDecision {
    data class PermissionRevoked(
        val exception: WatchPartyFirestorePermissionRevokedException
    ) : WatchPartyFirestoreErrorDecision()

    data class UnexpectedError(
        val errorCode: String
    ) : WatchPartyFirestoreErrorDecision()
}

internal fun classifyWatchPartyFirestoreErrorCode(
    roomId: String,
    stream: String,
    errorCodeName: String,
    logInfo: (String) -> Unit = { msg -> runCatching { Log.i("WatchPartyFirestore", msg) } },
    logError: (String) -> Unit = { msg -> runCatching { Log.e("WatchPartyFirestore", msg) } }
): WatchPartyFirestoreErrorDecision {
    val normalized = errorCodeName.trim().uppercase()
    return if (normalized == "PERMISSION_DENIED") {
        logInfo("WatchParty Firestore access revoked (stream=$stream, code=PERMISSION_DENIED)")
        WatchPartyFirestoreErrorDecision.PermissionRevoked(
            WatchPartyFirestorePermissionRevokedException(
                roomId = roomId,
                stream = stream,
                detail = normalized
            )
        )
    } else {
        logError("WatchParty Firestore listener failure (stream=$stream, code=$normalized)")
        WatchPartyFirestoreErrorDecision.UnexpectedError(errorCode = normalized)
    }
}

internal fun classifyWatchPartyFirestoreError(
    roomId: String,
    stream: String,
    errorCode: FirebaseFirestoreException.Code,
    logInfo: (String) -> Unit = { msg -> runCatching { Log.i("WatchPartyFirestore", msg) } },
    logError: (String) -> Unit = { msg -> runCatching { Log.e("WatchPartyFirestore", msg) } }
): WatchPartyFirestoreErrorDecision {
    return classifyWatchPartyFirestoreErrorCode(
        roomId = roomId,
        stream = stream,
        errorCodeName = errorCode.name,
        logInfo = logInfo,
        logError = logError
    )
}

/**
 * Read-only real-time Firestore observation layer for Watch Party.
 *
 * Architectural & Security invariants:
 * - Always binds to the existing provisioned named Firestore database (`R.string.firestore_database_id`),
 *   NEVER calling parameterless `FirebaseFirestore.getInstance()`.
 * - Never performs direct client writes to Watch Party collections; all mutations are executed
 *   server-side by Cloud Functions Admin SDK.
 * - Never attaches listeners when `uid` or `roomId` is blank.
 * - Uses `ServerTimestampBehavior.ESTIMATE` and logs ONLY sanitized error codes (zero PII/email/UID/URL).
 */
class WatchPartyFirestoreService(context: Context) {

    private val appContext = context.applicationContext

    private val firebaseAvailable: Boolean
        get() = runCatching {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext) != null
            } else {
                true
            }
        }.getOrDefault(false)

    private val firestore: FirebaseFirestore? by lazy {
        if (!firebaseAvailable) {
            null
        } else {
            runCatching {
                val databaseId = appContext.getString(R.string.firestore_database_id)
                FirebaseFirestore.getInstance(databaseId)
            }.onFailure {
                Log.e(TAG, "Failed to initialize named Firestore instance for Watch Party")
            }.getOrNull()
        }
    }

    fun isAvailable(): Boolean = firestore != null

    fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?> {
        if (uid.isBlank() || roomId.isBlank()) return flowOf(null)
        val db = firestore ?: return flowOf(null)

        return callbackFlow {
            val registration = db.collection(WatchPartyConfig.COLLECTION_ROOMS)
                .document(roomId)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        when (val decision = classifyWatchPartyFirestoreError(roomId, "room", error.code)) {
                            is WatchPartyFirestoreErrorDecision.PermissionRevoked -> {
                                close(decision.exception)
                            }
                            is WatchPartyFirestoreErrorDecision.UnexpectedError -> {
                                close(error)
                            }
                        }
                        return@addSnapshotListener
                    }
                    if (snapshot == null || !snapshot.exists()) {
                        trySend(null)
                        return@addSnapshotListener
                    }
                    val room = runCatching {
                        snapshot.toObject(
                            WatchPartyRoom::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                        )
                    }.onFailure {
                        Log.w(TAG, "Failed to deserialize WatchPartyRoom snapshot")
                    }.getOrNull()
                    trySend(room)
                }

            awaitClose { registration.remove() }
        }
    }

    fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>> {
        if (uid.isBlank() || roomId.isBlank()) return flowOf(emptyList())
        val db = firestore ?: return flowOf(emptyList())

        return callbackFlow {
            val registration = db.collection(WatchPartyConfig.COLLECTION_ROOMS)
                .document(roomId)
                .collection(WatchPartyConfig.SUBCOLLECTION_PARTICIPANTS)
                .orderBy("joinedAt", Query.Direction.ASCENDING)
                .addSnapshotListener { snapshots, error ->
                    if (error != null) {
                        when (val decision = classifyWatchPartyFirestoreError(roomId, "participants", error.code)) {
                            is WatchPartyFirestoreErrorDecision.PermissionRevoked -> {
                                close(decision.exception)
                            }
                            is WatchPartyFirestoreErrorDecision.UnexpectedError -> {
                                close(error)
                            }
                        }
                        return@addSnapshotListener
                    }
                    val list = snapshots?.documents.orEmpty().mapNotNull { doc ->
                        runCatching {
                            doc.toObject(
                                WatchPartyParticipant::class.java,
                                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                            )
                        }.onFailure {
                            Log.w(TAG, "Skipping malformed participant snapshot")
                        }.getOrNull()
                    }
                    trySend(list)
                }

            awaitClose { registration.remove() }
        }
    }

    fun observeMessages(uid: String, roomId: String): Flow<List<WatchPartyChatMessage>> {
        if (uid.isBlank() || roomId.isBlank()) return flowOf(emptyList())
        val db = firestore ?: return flowOf(emptyList())

        return callbackFlow {
            val registration = db.collection(WatchPartyConfig.COLLECTION_ROOMS)
                .document(roomId)
                .collection(WatchPartyConfig.SUBCOLLECTION_MESSAGES)
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .limitToLast(WatchPartyConfig.MAX_OBSERVED_MESSAGES)
                .addSnapshotListener { snapshots, error ->
                    if (error != null) {
                        when (val decision = classifyWatchPartyFirestoreError(roomId, "messages", error.code)) {
                            is WatchPartyFirestoreErrorDecision.PermissionRevoked -> {
                                close(decision.exception)
                            }
                            is WatchPartyFirestoreErrorDecision.UnexpectedError -> {
                                close(error)
                            }
                        }
                        return@addSnapshotListener
                    }
                    val list = snapshots?.documents.orEmpty().mapNotNull { doc ->
                        runCatching {
                            doc.toObject(
                                WatchPartyChatMessage::class.java,
                                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                            )
                        }.onFailure {
                            Log.w(TAG, "Skipping malformed chat snapshot")
                        }.getOrNull()
                    }
                    trySend(list)
                }

            awaitClose { registration.remove() }
        }
    }

    companion object {
        private const val TAG = "WatchPartyFirestore"
    }
}
