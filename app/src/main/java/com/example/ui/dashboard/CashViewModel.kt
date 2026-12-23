package com.example.ui.dashboard

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.AppExportData
import com.example.data.model.CurrencyType
import com.example.data.model.Folder
import com.example.data.model.Person
import com.example.data.model.Transaction
import com.example.data.model.TransactionType
import com.example.data.model.UserProfile
import com.example.data.remote.extractFirestoreErrorMessage
import com.example.data.repository.TransactionRepository
import com.example.data.util.ParsedPdfData
import com.example.data.util.PdfParser
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class CashViewModel(
    private val repository: TransactionRepository,
    val currentUserId: String,
    val userEmail: String,
    val userDisplayName: String
) : ViewModel() {

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    fun clearSyncError() {
        _syncError.value = null
    }

    private val _isPersonsLoaded = MutableStateFlow(false)
    val isInitialLoading: StateFlow<Boolean> = _isPersonsLoaded
        .map { !it }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = true
        )

    private fun <T> Flow<T>.unwrapFirestoreErrors(fallback: T, label: String): Flow<T> = catch { error ->
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        Log.w(TAG, "Error observing $label", firestoreError ?: error)
        _syncError.value = extractFirestoreErrorMessage(error, "Impossible de synchroniser $label.")
        emit(fallback)
    }

    fun ensureUserProfile(user: FirebaseUser) = viewModelScope.launch {
        repository.ensureUserProfile(user).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible d'initialiser le profil cloud.")
        }
    }

    val userProfile: StateFlow<UserProfile?> = repository.observeUserProfile(currentUserId)
        .unwrapFirestoreErrors(null, "le profil")
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = null
        )

    val sources: StateFlow<List<String>> = userProfile
        .map { profile -> profile?.sources?.takeIf { it.isNotEmpty() } ?: UserProfile.DEFAULT_SOURCES }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UserProfile.DEFAULT_SOURCES
        )

    val autoSync: StateFlow<Boolean> = userProfile
        .map { it?.autoSync ?: true }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = true
        )

    fun addSource(source: String) = viewModelScope.launch {
        val clean = source.trim()
        if (clean.isEmpty()) return@launch
        val updated = (sources.value + clean).distinct().sorted()
        repository.updateSources(currentUserId, updated).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible d'ajouter cette origine.")
        }
    }

    fun removeSource(source: String) = viewModelScope.launch {
        val updated = sources.value.filterNot { it == source }
        repository.updateSources(currentUserId, updated).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de supprimer cette origine.")
        }
    }

    fun setAutoSync(enabled: Boolean) = viewModelScope.launch {
        repository.updateAutoSync(currentUserId, enabled).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de mettre à jour la préférence.")
        }
    }

    private val _parsedPdfData = MutableStateFlow<List<ParsedPdfData>>(emptyList())
    val parsedPdfData: StateFlow<List<ParsedPdfData>> = _parsedPdfData.asStateFlow()

    fun parsePdf(context: Context, uri: Uri) = viewModelScope.launch {
        try {
            val text = PdfParser.extractTextFromPdf(context, uri)
            val parsedList = PdfParser.parseText(text)
            _parsedPdfData.value = parsedList

            val personId = _selectedPersonId.value.orEmpty()
            val folderResult = repository.getOrCreatePdfExportFolder(currentUserId, personId)
            val folder = folderResult.getOrElse { error ->
                _syncError.value = extractFirestoreErrorMessage(error, "Impossible de créer le dossier d'import PDF.")
                return@launch
            }

            parsedList.forEach { parsed ->
                val transaction = Transaction(
                    folderId = folder.id,
                    dateMillis = parsed.dateMillis ?: System.currentTimeMillis(),
                    amount = (parsed.amount ?: 0.0).coerceAtLeast(0.0),
                    missionObject = parsed.description ?: "Import PDF",
                    type = parsed.type.name,
                    source = "",
                    currency = CurrencyType.DZD.name,
                    photoUris = uri.toString().take(1000)
                )
                repository.insertTransaction(currentUserId, transaction)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse PDF", e)
            _syncError.value = "Erreur lors de l'analyse du PDF."
        }
    }

    fun clearParsedPdfData() {
        _parsedPdfData.value = emptyList()
    }

    val persons: StateFlow<List<Person>> = repository.observePersons(currentUserId)
        .onEach { _isPersonsLoaded.value = true }
        .unwrapFirestoreErrors(emptyList(), "les personnes")
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    private val _selectedPersonId = MutableStateFlow<String?>(null)
    val selectedPersonId: StateFlow<String?> = _selectedPersonId.asStateFlow()

    fun selectPerson(personId: String?) {
        _selectedPersonId.value = personId
        _selectedFolderId.value = null
    }

    fun addPerson(name: String) = viewModelScope.launch {
        repository.insertPerson(currentUserId, name).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible d'ajouter la personne.")
        }
    }

    fun updatePerson(person: Person) = viewModelScope.launch {
        repository.updatePerson(currentUserId, person).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de modifier la personne.")
        }
    }

    fun deletePerson(person: Person) = viewModelScope.launch {
        repository.deletePerson(currentUserId, person.id).onSuccess {
            if (_selectedPersonId.value == person.id) {
                _selectedPersonId.value = null
                _selectedFolderId.value = null
            }
        }.onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de supprimer la personne.")
        }
    }

    private val allFolders: StateFlow<List<Folder>> = repository.observeFolders(currentUserId)
        .unwrapFirestoreErrors(emptyList(), "les dossiers")
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val folders: StateFlow<List<Folder>> = combine(allFolders, _selectedPersonId) { list, personId ->
        if (personId == null) emptyList() else list.filter { it.personId == personId }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = emptyList()
    )

    val allTransactions: StateFlow<List<Transaction>> = repository.observeTransactions(currentUserId)
        .unwrapFirestoreErrors(emptyList(), "les transactions")
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    private val _selectedFolderId = MutableStateFlow<String?>(null)
    val selectedFolderId: StateFlow<String?> = _selectedFolderId.asStateFlow()

    fun selectFolder(folderId: String?) {
        _selectedFolderId.value = folderId
    }

    val transactions: StateFlow<List<Transaction>> = _selectedFolderId
        .flatMapLatest { folderId ->
            if (folderId.isNullOrBlank()) {
                flowOf(emptyList())
            } else {
                repository.observeTransactionsForFolder(currentUserId, folderId)
                    .unwrapFirestoreErrors(emptyList(), "les transactions du dossier")
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val totalCashIn: StateFlow<Double> = transactions
        .map { list -> list.filter { it.transactionType == TransactionType.CASH_IN }.sumOf { it.amount } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = 0.0
        )

    val totalCashOut: StateFlow<Double> = transactions
        .map { list -> list.filter { it.transactionType == TransactionType.CASH_OUT }.sumOf { it.amount } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = 0.0
        )

    val balance: StateFlow<Double> = combine(totalCashIn, totalCashOut) { cashIn, cashOut ->
        cashIn - cashOut
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = 0.0
    )

    fun addFolder(folder: Folder) = viewModelScope.launch {
        repository.insertFolder(currentUserId, folder).onSuccess { newId ->
            if (_selectedFolderId.value == null) {
                _selectedFolderId.value = newId
            }
        }.onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de créer le dossier.")
        }
    }

    fun updateFolder(folder: Folder) = viewModelScope.launch {
        repository.updateFolder(currentUserId, folder).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de modifier le dossier.")
        }
    }

    fun deleteFolder(folder: Folder) = viewModelScope.launch {
        repository.deleteFolder(currentUserId, folder.id).onSuccess {
            if (_selectedFolderId.value == folder.id) {
                _selectedFolderId.value = null
            }
        }.onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de supprimer le dossier.")
        }
    }

    suspend fun getTransactionById(id: String): Transaction? {
        return repository.getTransactionById(currentUserId, id)
    }

    fun addTransaction(transaction: Transaction) = viewModelScope.launch {
        repository.insertTransaction(currentUserId, transaction).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible d'ajouter la transaction.")
        }
    }

    fun updateTransaction(transaction: Transaction) = viewModelScope.launch {
        repository.updateTransaction(currentUserId, transaction).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de modifier la transaction.")
        }
    }

    fun deleteTransaction(transaction: Transaction) = viewModelScope.launch {
        repository.deleteTransaction(currentUserId, transaction).onFailure { error ->
            _syncError.value = extractFirestoreErrorMessage(error, "Impossible de supprimer la transaction.")
        }
    }

    suspend fun getExportDataJson(): String {
        val personsList = repository.observePersons(currentUserId).first()
        val foldersList = repository.observeFolders(currentUserId).first()
        val transactionsList = repository.observeTransactions(currentUserId).first()
        val sourcesList = sources.value
        val data = AppExportData(
            persons = personsList,
            folders = foldersList,
            transactions = transactionsList,
            sources = sourcesList
        )
        return Gson().toJson(data)
    }

    fun importDataJson(jsonString: String, onComplete: (Boolean) -> Unit = {}) = viewModelScope.launch {
        try {
            val data = Gson().fromJson(jsonString, AppExportData::class.java)
            if (data == null) {
                _syncError.value = "Fichier JSON invalide."
                onComplete(false)
                return@launch
            }
            val result = repository.importAllData(
                userId = currentUserId,
                persons = data.persons,
                folders = data.folders,
                transactions = data.transactions,
                sources = data.sources
            )
            result.onSuccess {
                onComplete(true)
            }.onFailure { error ->
                _syncError.value = extractFirestoreErrorMessage(error, "Impossible d'importer la sauvegarde.")
                onComplete(false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import JSON", e)
            _syncError.value = "Erreur lors de la lecture du fichier JSON."
            onComplete(false)
        }
    }

    private companion object {
        const val TAG = "CashViewModel"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
