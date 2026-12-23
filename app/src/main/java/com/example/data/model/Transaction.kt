package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.Exclude
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class TransactionType {
    CASH_IN,
    CASH_OUT
}

@Keep
@IgnoreExtraProperties
data class Transaction(
    @DocumentId val id: String = "",
    val userId: String = "",
    val folderId: String = "",
    val type: String = TransactionType.CASH_OUT.name,
    val amount: Double = 0.0,
    val currency: String = CurrencyType.DZD.name,
    val source: String = "",
    val missionObject: String = "",
    val dateMillis: Long = 0L,
    val photoUris: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    @get:Exclude
    val transactionType: TransactionType
        get() = enumValues<TransactionType>().firstOrNull { it.name == type } ?: TransactionType.CASH_OUT

    @get:Exclude
    val currencyType: CurrencyType
        get() = enumValues<CurrencyType>().firstOrNull { it.name == currency } ?: CurrencyType.DZD
}
