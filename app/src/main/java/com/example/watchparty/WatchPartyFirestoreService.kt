package com.example.watchparty

import android.content.Context
import android.util.Log
import com.example.R
import com.example.billing.OperationType
import com.example.billing.handleFirestoreError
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
 * Watch Party room (e.g., when the host closes the room and `status` transitions to `CLOSED`).
 */
class WatchPartyFirestorePermissionRevokedException(
    val roomId: String,
    detail: String
) : Exception("Firestore permission revoked for room=$roomId: $detail")

/**
 * Read-only real-time Firestore observation layer for Watch Party.
 *
 * Architectural & Security invariants:
 * - Always binds to the existing provisioned named Firestore database (`R.string.firestore_database_id`),
 *   NEVER calling parameterless `FirebaseFirestore.getInstance()`.
 * - Never performs direct client writes to Watch Party collections; all mutations are executed
 *   server-side by Cloud Functions Admin SDK.
 * - Never attaches listeners when `uid` or `roomId` is blank.
 * - Uses `ServerTimestampBehavior.ESTIMATE` and logs all listener errors via [handleFirestoreError].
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
            }.onFailure { err ->
                Log.e(TAG, "Failed to initialize named Firestore instance for Watch Party", err)
            }.getOrNull()
        }
    }

    fun isAvailable(): Boolean = firestore != null

    fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?> {
        if (uid.isBlank() || roomId.isBlank()) return flowOf(null)
        val db = firestore ?: return flowOf(null)
        val path = "${WatchPartyConfig.COLLECTION_ROOMS}/$roomId"

        return callbackFlow {
            val registration = db.collection(WatchPartyConfig.COLLECTION_ROOMS)
                .document(roomId)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                            Log.i(TAG, "Firestore read permission revoked for closed/revoked room=$roomId")
                            close(
                                WatchPartyFirestorePermissionRevokedException(
                                    roomId = roomId,
                                    detail = error.message.orEmpty()
                                )
                            )
                            return@addSnapshotListener
                        }
                        handleFirestoreError(error, OperationType.GET, path)
                        close(error)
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
                    }.onFailure { err ->
                        Log.e(TAG, "Failed to deserialize WatchPartyRoom at $path", err)
                    }.getOrNull()
                    trySend(room)
                }

            awaitClose { registration.remove() }
        }
    }

    fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>> {
        if (uid.isBlank() || roomId.isBlank()) return flowOf(emptyList())
        val db = firestore ?: return flowOf(emptyList())
        val path = "${WatchPartyConfig.COLLECTION_ROOMS}/$roomId/${WatchPartyConfig.SUBCOLLECTION_PARTICIPANTS}"

        return callbackFlow {
            val registration = db.collection(WatchPartyConfig.COLLECTION_ROOMS)
                .document(roomId)
                .collection(WatchPartyConfig.SUBCOLLECTION_PARTICIPANTS)
                .orderBy("joinedAt", Query.Direction.ASCENDING)
                .addSnapshotListener { snapshots, error ->
                    if (error != null) {
                        handleFirestoreError(error, OperationType.LIST, path)
                        close(error)
                        return@addSnapshotListener
                    }
                    val list = snapshots?.documents.orEmpty().mapNotNull { doc ->
                        runCatching {
                            doc.toObject(
                                WatchPartyParticipant::class.java,
                                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "Skipping malformed participant doc ${doc.id}: ${err.message}")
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
        val path = "${WatchPartyConfig.COLLECTION_ROOMS}/$roomId/${WatchPartyConfig.SUBCOLLECTION_MESSAGES}"

        return callbackFlow {
            val registration = db.collection(WatchPartyConfig.COLLECTION_ROOMS)
                .document(roomId)
                .collection(WatchPartyConfig.SUBCOLLECTION_MESSAGES)
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .limitToLast(WatchPartyConfig.MAX_OBSERVED_MESSAGES)
                .addSnapshotListener { snapshots, error ->
                    if (error != null) {
                        handleFirestoreError(error, OperationType.LIST, path)
                        close(error)
                        return@addSnapshotListener
                    }
                    val list = snapshots?.documents.orEmpty().mapNotNull { doc ->
                        runCatching {
                            doc.toObject(
                                WatchPartyChatMessage::class.java,
                                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "Skipping malformed chat doc ${doc.id}: ${err.message}")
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
