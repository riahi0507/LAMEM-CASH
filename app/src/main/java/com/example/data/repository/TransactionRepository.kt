package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.model.Folder
import com.example.data.model.Person
import com.example.data.model.Transaction
import com.example.data.model.UserProfile
import com.example.data.remote.OperationType
import com.example.data.remote.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TransactionRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("L'utilisateur doit être connecté avec Google pour accéder aux données.")
    }

    private fun userDoc(uid: String) = db.collection("users").document(uid)
    private fun personsCol(uid: String) = userDoc(uid).collection("persons")
    private fun foldersCol(uid: String) = userDoc(uid).collection("folders")
    private fun transactionsCol(uid: String) = userDoc(uid).collection("transactions")

    private fun formatFolderName(personName: String, startMillis: Long, endMillis: Long): String {
        val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale.FRANCE)
        val startStr = dateFormat.format(Date(startMillis))
        val endStr = dateFormat.format(Date(endMillis))
        return "$personName - Dépenses du $startStr au $endStr".take(200)
    }

    private fun <T> Flow<T>.logFirestoreStreamErrors(uid: String, path: String): Flow<T> = catch { error ->
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val exceptionToLog = firestoreError ?: (error as? Exception)
        if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, OperationType.LIST, path)
        }
        throw error
    }

    // --- User Profile & Synced Preferences ---

    suspend fun ensureUserProfile(user: FirebaseUser): Result<Unit> {
        val uid = user.uid
        val path = "users/$uid"
        return try {
            val currentUid = requireUserId()
            check(currentUid == uid) { "Session utilisateur modifiée." }
            val ref = userDoc(uid)
            val snapshot = ref.get().await()
            val email = user.email.orEmpty().take(200)
            val displayName = user.displayName.orEmpty().take(150)
            if (!snapshot.exists()) {
                val payload = mapOf(
                    "userId" to uid,
                    "email" to email,
                    "displayName" to displayName,
                    "sources" to UserProfile.DEFAULT_SOURCES,
                    "autoSync" to true,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                ref.set(payload).await()
            } else {
                val updates = mapOf(
                    "email" to email,
                    "displayName" to displayName,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                ref.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    fun observeUserProfile(userId: String): Flow<UserProfile?> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Session utilisateur modifiée." }
        emitAll(
            userDoc(uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObject(UserProfile::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .logFirestoreStreamErrors(uid, "users/$uid")
        )
    }

    suspend fun updateSources(userId: String, sources: List<String>): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            val sanitized = sources
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .take(50)
            userDoc(uid).update(
                mapOf(
                    "sources" to sanitized,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateAutoSync(userId: String, enabled: Boolean): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            userDoc(uid).update(
                mapOf(
                    "autoSync" to enabled,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    // --- Persons ---

    fun observePersons(userId: String): Flow<List<Person>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Session utilisateur modifiée." }
        emitAll(
            personsCol(uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(Person::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedBy { it.name.lowercase(Locale.FRANCE) }
                }
                .logFirestoreStreamErrors(uid, "users/$uid/persons")
        )
    }

    suspend fun insertPerson(userId: String, name: String): Result<String> {
        var path = "users/$userId/persons"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            val cleanName = name.trim().take(100)
            require(cleanName.isNotEmpty()) { "Le nom ne peut pas être vide." }
            val docRef = personsCol(uid).document()
            path = docRef.path
            val payload = mapOf(
                "userId" to uid,
                "name" to cleanName,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun updatePerson(userId: String, person: Person): Result<Unit> {
        val path = "users/$userId/persons/${person.id}"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(person.id.isNotBlank()) { "ID de personne invalide." }
            val cleanName = person.name.trim().take(100)
            require(cleanName.isNotEmpty()) { "Le nom ne peut pas être vide." }
            personsCol(uid).document(person.id).update(
                mapOf(
                    "name" to cleanName,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deletePerson(userId: String, personId: String): Result<Unit> {
        val path = "users/$userId/persons/$personId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(personId.isNotBlank()) { "ID de personne invalide." }
            personsCol(uid).document(personId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    // --- Folders ---

    fun observeFolders(userId: String): Flow<List<Folder>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Session utilisateur modifiée." }
        emitAll(
            foldersCol(uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(Folder::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.startDateMillis }
                }
                .logFirestoreStreamErrors(uid, "users/$uid/folders")
        )
    }

    private suspend fun getPersonName(uid: String, personId: String): String {
        if (personId.isBlank()) return "Dossier"
        return try {
            val doc = personsCol(uid).document(personId).get().await()
            doc.getString("name")?.takeIf { it.isNotBlank() } ?: "Dossier"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, "users/$uid/persons/$personId")
            "Dossier"
        }
    }

    suspend fun insertFolder(userId: String, folder: Folder): Result<String> {
        var path = "users/$userId/folders"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            val startMillis = folder.startDateMillis.coerceAtLeast(0L)
            val endMillis = System.currentTimeMillis().coerceAtLeast(0L)
            val personName = getPersonName(uid, folder.personId)
            val computedName = formatFolderName(personName, startMillis, endMillis)
            val docRef = foldersCol(uid).document()
            path = docRef.path
            val payload = mapOf(
                "userId" to uid,
                "name" to computedName,
                "personId" to folder.personId,
                "startDateMillis" to startMillis,
                "endDateMillis" to endMillis,
                "settled" to folder.settled,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateFolder(userId: String, folder: Folder): Result<Unit> {
        val path = "users/$userId/folders/${folder.id}"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(folder.id.isNotBlank()) { "ID de dossier invalide." }
            val docRef = foldersCol(uid).document(folder.id)
            val existing = docRef.get().await()
                .toObject(Folder::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val wasSettled = existing?.settled ?: false
            val endMillis = when {
                folder.settled && !wasSettled -> System.currentTimeMillis()
                folder.settled -> folder.endDateMillis
                else -> System.currentTimeMillis()
            }.coerceAtLeast(0L)

            val txs = transactionsCol(uid).whereEqualTo("folderId", folder.id).get().await()
                .toObjects(Transaction::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val startMillis = (if (txs.isNotEmpty()) txs.minOf { it.dateMillis } else folder.startDateMillis)
                .coerceAtLeast(0L)
            val personName = getPersonName(uid, folder.personId)
            val newName = formatFolderName(personName, startMillis, endMillis)

            docRef.update(
                mapOf(
                    "name" to newName,
                    "personId" to folder.personId,
                    "startDateMillis" to startMillis,
                    "endDateMillis" to endMillis,
                    "settled" to folder.settled,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteFolder(userId: String, folderId: String): Result<Unit> {
        val path = "users/$userId/folders/$folderId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(folderId.isNotBlank()) { "ID de dossier invalide." }
            val txsSnapshot = transactionsCol(uid).whereEqualTo("folderId", folderId).get().await()
            val batch = db.batch()
            txsSnapshot.documents.forEach { batch.delete(it.reference) }
            batch.delete(foldersCol(uid).document(folderId))
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun getOrCreatePdfExportFolder(userId: String, personId: String): Result<Folder> {
        val path = "users/$userId/folders"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            val todayPrefix = "Backup " + SimpleDateFormat("yyyy-MM-dd", Locale.FRANCE).format(Date())
            val existing = foldersCol(uid).get().await()
                .toObjects(Folder::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                .firstOrNull { it.name.startsWith(todayPrefix) && it.personId == personId }
            if (existing != null) return Result.success(existing)

            val now = System.currentTimeMillis().coerceAtLeast(0L)
            val docRef = foldersCol(uid).document()
            val payload = mapOf(
                "userId" to uid,
                "name" to todayPrefix.take(200),
                "personId" to personId,
                "startDateMillis" to now,
                "endDateMillis" to now,
                "settled" to false,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(
                Folder(
                    id = docRef.id,
                    userId = uid,
                    name = todayPrefix,
                    personId = personId,
                    startDateMillis = now,
                    endDateMillis = now,
                    settled = false
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    private suspend fun updateFolderDatesAndName(uid: String, folderId: String) {
        if (folderId.isBlank()) return
        val folderRef = foldersCol(uid).document(folderId)
        val folder = folderRef.get().await()
            .toObject(Folder::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) ?: return
        val txs = transactionsCol(uid).whereEqualTo("folderId", folderId).get().await()
            .toObjects(Transaction::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        val startMillis = (if (txs.isNotEmpty()) txs.minOf { it.dateMillis } else folder.startDateMillis)
            .coerceAtLeast(0L)
        val endMillis = (if (folder.settled) folder.endDateMillis else System.currentTimeMillis())
            .coerceAtLeast(0L)
        val personName = getPersonName(uid, folder.personId)
        val newName = formatFolderName(personName, startMillis, endMillis)
        folderRef.update(
            mapOf(
                "name" to newName,
                "startDateMillis" to startMillis,
                "endDateMillis" to endMillis,
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    // --- Transactions ---

    fun observeTransactions(userId: String): Flow<List<Transaction>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Session utilisateur modifiée." }
        emitAll(
            transactionsCol(uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(Transaction::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedBy { it.dateMillis }
                }
                .logFirestoreStreamErrors(uid, "users/$uid/transactions")
        )
    }

    fun observeTransactionsForFolder(userId: String, folderId: String): Flow<List<Transaction>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Session utilisateur modifiée." }
        emitAll(
            transactionsCol(uid)
                .whereEqualTo("folderId", folderId)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(Transaction::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedBy { it.dateMillis }
                }
                .logFirestoreStreamErrors(uid, "users/$uid/transactions")
        )
    }

    suspend fun getTransactionById(userId: String, transactionId: String): Transaction? {
        if (transactionId.isBlank()) return null
        val path = "users/$userId/transactions/$transactionId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            transactionsCol(uid).document(transactionId).get().await()
                .toObject(Transaction::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, path)
            null
        }
    }

    suspend fun insertTransaction(userId: String, transaction: Transaction): Result<String> {
        var path = "users/$userId/transactions"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(transaction.folderId.isNotBlank()) { "Dossier invalide." }
            require(transaction.amount >= 0.0) { "Le montant doit être positif ou nul." }
            val docRef = transactionsCol(uid).document()
            path = docRef.path
            val payload = mapOf(
                "userId" to uid,
                "folderId" to transaction.folderId,
                "type" to transaction.transactionType.name,
                "amount" to transaction.amount,
                "currency" to transaction.currencyType.name,
                "source" to transaction.source.trim().take(150),
                "missionObject" to transaction.missionObject.trim().take(500),
                "dateMillis" to transaction.dateMillis.coerceAtLeast(0L),
                "photoUris" to transaction.photoUris.take(1000),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            updateFolderDatesAndName(uid, transaction.folderId)
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateTransaction(userId: String, transaction: Transaction): Result<Unit> {
        val path = "users/$userId/transactions/${transaction.id}"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(transaction.id.isNotBlank()) { "ID de transaction invalide." }
            require(transaction.folderId.isNotBlank()) { "Dossier invalide." }
            require(transaction.amount >= 0.0) { "Le montant doit être positif ou nul." }
            transactionsCol(uid).document(transaction.id).update(
                mapOf(
                    "folderId" to transaction.folderId,
                    "type" to transaction.transactionType.name,
                    "amount" to transaction.amount,
                    "currency" to transaction.currencyType.name,
                    "source" to transaction.source.trim().take(150),
                    "missionObject" to transaction.missionObject.trim().take(500),
                    "dateMillis" to transaction.dateMillis.coerceAtLeast(0L),
                    "photoUris" to transaction.photoUris.take(1000),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            updateFolderDatesAndName(uid, transaction.folderId)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteTransaction(userId: String, transaction: Transaction): Result<Unit> {
        val path = "users/$userId/transactions/${transaction.id}"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }
            require(transaction.id.isNotBlank()) { "ID de transaction invalide." }
            transactionsCol(uid).document(transaction.id).delete().await()
            updateFolderDatesAndName(uid, transaction.folderId)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    // --- JSON Export / Import ---

    suspend fun importAllData(
        userId: String,
        persons: List<Person>,
        folders: List<Folder>,
        transactions: List<Transaction>,
        sources: List<String>
    ): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Session utilisateur modifiée." }

            val personIdMap = mutableMapOf<String, String>()
            for (person in persons) {
                if (person.name.isBlank()) continue
                val newRef = personsCol(uid).document()
                personIdMap[person.id] = newRef.id
                newRef.set(
                    mapOf(
                        "userId" to uid,
                        "name" to person.name.trim().take(100),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            val folderIdMap = mutableMapOf<String, String>()
            for (folder in folders) {
                val mappedPersonId = personIdMap[folder.personId] ?: folder.personId
                val newRef = foldersCol(uid).document()
                folderIdMap[folder.id] = newRef.id
                newRef.set(
                    mapOf(
                        "userId" to uid,
                        "name" to folder.name.trim().ifEmpty { "Dossier" }.take(200),
                        "personId" to mappedPersonId,
                        "startDateMillis" to folder.startDateMillis.coerceAtLeast(0L),
                        "endDateMillis" to folder.endDateMillis.coerceAtLeast(0L),
                        "settled" to folder.settled,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            for (tx in transactions) {
                val mappedFolderId = folderIdMap[tx.folderId] ?: continue
                val newRef = transactionsCol(uid).document()
                newRef.set(
                    mapOf(
                        "userId" to uid,
                        "folderId" to mappedFolderId,
                        "type" to tx.transactionType.name,
                        "amount" to tx.amount.coerceAtLeast(0.0),
                        "currency" to tx.currencyType.name,
                        "source" to tx.source.trim().take(150),
                        "missionObject" to tx.missionObject.trim().take(500),
                        "dateMillis" to tx.dateMillis.coerceAtLeast(0L),
                        "photoUris" to tx.photoUris.take(1000),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            if (sources.isNotEmpty()) {
                val merged = (UserProfile.DEFAULT_SOURCES + sources)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .sorted()
                    .take(50)
                userDoc(uid).update(
                    mapOf(
                        "sources" to merged,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }
}
