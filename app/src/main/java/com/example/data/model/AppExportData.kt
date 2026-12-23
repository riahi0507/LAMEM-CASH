package com.example.data.model

data class AppExportData(
    val persons: List<Person> = emptyList(),
    val folders: List<Folder> = emptyList(),
    val transactions: List<Transaction> = emptyList(),
    val sources: List<String> = emptyList()
)
