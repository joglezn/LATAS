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
    val terms: String,
    /** Vector of the piece for the semantic search (see DenseIndex); null until the embeddings model has processed it. */
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val embedding: ByteArray? = null
)

/** A piece without its text: what the in-memory index is built from (the text stays in the database). */
data class ChunkTerms(val id: Long, val docId: Long, val page: Int, val terms: String, val textLen: Int)

/** A piece's id and stored vector. */
class ChunkVector(val id: Long, val embedding: ByteArray)

/** A piece's id and text, whose vector is still missing. */
data class ChunkPending(val id: Long, val text: String)

/** A piece with text and tokens, to re-tokenize it. */
data class ChunkRaw(val id: Long, val text: String, val terms: String)

/** A piece's id and text, loaded for the few pieces a question chooses. */
data class ChunkText(val id: Long, val text: String)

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

    @Query("SELECT id, docId, page, terms, length(text) AS textLen FROM knowledge_chunks WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun termsPage(after: Long, limit: Int): List<ChunkTerms>

    @Query("SELECT id, text, terms FROM knowledge_chunks WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun rawPage(after: Long, limit: Int): List<ChunkRaw>

    @Query("UPDATE knowledge_chunks SET terms = :terms WHERE id = :id")
    suspend fun setTerms(id: Long, terms: String)

    @Query("SELECT id, text FROM knowledge_chunks WHERE id IN (:ids)")
    suspend fun texts(ids: List<Long>): List<ChunkText>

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

    @Query("SELECT id, embedding FROM knowledge_chunks WHERE embedding IS NOT NULL AND id > :after ORDER BY id LIMIT :limit")
    suspend fun vectorsPage(after: Long, limit: Int): List<ChunkVector>

    @Query("SELECT id, text FROM knowledge_chunks WHERE embedding IS NULL AND id > :after ORDER BY id LIMIT :limit")
    suspend fun pendingPage(after: Long, limit: Int): List<ChunkPending>

    @Query("SELECT COUNT(*) FROM knowledge_chunks WHERE embedding IS NULL")
    suspend fun countPending(): Int

    @Query("SELECT COUNT(*) FROM knowledge_chunks WHERE embedding IS NOT NULL")
    suspend fun countEmbedded(): Int

    @Query("UPDATE knowledge_chunks SET embedding = :embedding WHERE id = :id")
    suspend fun setEmbedding(id: Long, embedding: ByteArray?)

    @Query("UPDATE knowledge_chunks SET embedding = NULL")
    suspend fun clearEmbeddings()
}
