// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

/** A document the user added to the offline knowledge (a PDF or a text file). */
@Entity(tableName = "knowledge_docs")
data class KnowledgeDocEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val pages: Int,
    val chunks: Int,
    val chars: Long,
    val addedAt: Long,
    /** Collection the document belongs to ("" = none). The user picks a topic to answer from only its documents. */
    @ColumnInfo(defaultValue = "''") val topic: String = ""
)

/** One searchable piece of a document. [terms] are its tokens (see Tokenizer), space separated. */
@Entity(tableName = "knowledge_chunks", indices = [Index("docId")])
data class KnowledgeChunkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val docId: Long,
    val page: Int,
    val text: String,
    val terms: String
)

@Dao
interface KnowledgeDao {
    @Insert
    suspend fun insertDoc(doc: KnowledgeDocEntity): Long

    @Insert
    suspend fun insertChunks(chunks: List<KnowledgeChunkEntity>)

    @Query("SELECT * FROM knowledge_docs ORDER BY addedAt DESC")
    suspend fun docs(): List<KnowledgeDocEntity>

    @Query("SELECT * FROM knowledge_chunks WHERE id = :id")
    suspend fun chunk(id: Long): KnowledgeChunkEntity?

    @Query("SELECT * FROM knowledge_docs WHERE id = :id")
    suspend fun doc(id: Long): KnowledgeDocEntity?

    @Query("SELECT * FROM knowledge_chunks")
    suspend fun allChunks(): List<KnowledgeChunkEntity>

    @Query("UPDATE knowledge_docs SET topic = :topic WHERE id = :docId")
    suspend fun setTopic(docId: Long, topic: String)

    @Query("DELETE FROM knowledge_chunks WHERE docId = :docId")
    suspend fun deleteChunks(docId: Long)

    @Query("DELETE FROM knowledge_docs WHERE id = :docId")
    suspend fun deleteDoc(docId: Long)

    @Query("DELETE FROM knowledge_chunks")
    suspend fun deleteAllChunks()

    @Query("DELETE FROM knowledge_docs")
    suspend fun deleteAllDocs()

    @Query("SELECT COUNT(*) FROM knowledge_chunks")
    suspend fun countChunks(): Int
}
