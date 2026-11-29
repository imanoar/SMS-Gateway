package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class MessageStatusCounts(
    val pendingCount: Int,
    val sentCount: Int,
    val deliveredCount: Int,
    val failedCount: Int,
    val unknownCount: Int,
    val simulatedCount: Int
)

data class TodayStatusCounts(
    val sentToday: Int,
    val deliveredToday: Int,
    val failedToday: Int,
    val unknownToday: Int
)

data class SimSegmentUsage(
    val simSubscriptionId: Int?,
    val simDisplayName: String?,
    val totalSegments: Int,
    val totalMessages: Int
)

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages WHERE source = :source ORDER BY createdAtEpochMs DESC")
    fun observeBySource(source: String): Flow<List<MessageRecordEntity>>

    @Query("SELECT * FROM messages ORDER BY createdAtEpochMs DESC")
    fun observeAll(): Flow<List<MessageRecordEntity>>

    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<MessageRecordEntity?>

    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): MessageRecordEntity?

    @Query("SELECT * FROM messages WHERE jobId = :jobId LIMIT 1")
    suspend fun getByJobId(jobId: String): MessageRecordEntity?

    @Query(
        """
        SELECT
            SUM(CASE WHEN status IN ('queued', 'claimed', 'submitting') THEN 1 ELSE 0 END) AS pendingCount,
            SUM(CASE WHEN status = 'sent' THEN 1 ELSE 0 END) AS sentCount,
            SUM(CASE WHEN status = 'delivered' THEN 1 ELSE 0 END) AS deliveredCount,
            SUM(CASE WHEN status IN ('failed', 'expired', 'cancelled') THEN 1 ELSE 0 END) AS failedCount,
            SUM(CASE WHEN status = 'unknown' THEN 1 ELSE 0 END) AS unknownCount,
            SUM(CASE WHEN status = 'simulated' THEN 1 ELSE 0 END) AS simulatedCount
        FROM messages
        """
    )
    fun observeStatusCounts(): Flow<MessageStatusCounts>

    @Query(
        """
        SELECT COUNT(*) FROM messages
        WHERE source = 'local'
          AND mode = 'real'
          AND dispatchIntentCommitted = 1
          AND createdAtEpochMs >= :sinceEpochMs
        """
    )
    suspend fun countLocalRealAttemptsSince(sinceEpochMs: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM messages
        WHERE source = 'local'
          AND mode = 'real'
          AND dispatchIntentCommitted = 1
          AND createdAtEpochMs >= :sinceEpochMs
        """
    )
    fun observeLocalRealAttemptsSince(sinceEpochMs: Long): Flow<Int>

    @Query(
        """
        SELECT * FROM messages
        WHERE dispatchIntentCommitted = 1
          AND status = 'submitting'
        """
    )
    suspend fun getInFlightCommittedMessages(): List<MessageRecordEntity>

    @Query(
        """
        SELECT * FROM messages
        WHERE dispatchIntentCommitted = 1
          AND status = 'submitting'
          AND updatedAtEpochMs < :processStartWallMs
          AND updatedAtEpochMs <= :cutoffEpochMs
        """
    )
    suspend fun getInFlightCommittedMessagesBefore(
        processStartWallMs: Long,
        cutoffEpochMs: Long
    ): List<MessageRecordEntity>

    @Query(
        """
        SELECT
            COALESCE(SUM(CASE WHEN status IN ('sent', 'delivered') THEN 1 ELSE 0 END), 0) AS sentToday,
            COALESCE(SUM(CASE WHEN status = 'delivered' THEN 1 ELSE 0 END), 0) AS deliveredToday,
            COALESCE(SUM(CASE WHEN status IN ('failed', 'expired', 'cancelled') THEN 1 ELSE 0 END), 0) AS failedToday,
            COALESCE(SUM(CASE WHEN status = 'unknown' THEN 1 ELSE 0 END), 0) AS unknownToday
        FROM messages
        WHERE createdAtEpochMs >= :sinceEpochMs
          AND mode = 'real'
        """
    )
    fun observeTodayStatusCounts(sinceEpochMs: Long): Flow<TodayStatusCounts>

    @Query(
        """
        SELECT
            simSubscriptionId,
            simDisplayName,
            COALESCE(SUM(segmentCount), 0) AS totalSegments,
            COUNT(*) AS totalMessages
        FROM messages
        WHERE mode = 'real'
          AND dispatchIntentCommitted = 1
          AND createdAtEpochMs >= :sinceEpochMs
        GROUP BY simSubscriptionId, simDisplayName
        """
    )
    fun observeSimSegmentUsageSince(sinceEpochMs: Long): Flow<List<SimSegmentUsage>>

    @Query(
        """
        SELECT * FROM messages
        WHERE dispatchIntentCommitted = 1
          AND status = 'submitting'
          AND updatedAtEpochMs <= :cutoffEpochMs
        """
    )
    suspend fun getTimedOutSubmittingMessages(cutoffEpochMs: Long): List<MessageRecordEntity>

    @Query(
        """
        SELECT * FROM messages
        WHERE status = 'sent'
          AND deliveryConfirmationStatus = 'PENDING'
          AND sentAtEpochMs IS NOT NULL
          AND sentAtEpochMs <= :cutoffEpochMs
        """
    )
    suspend fun getTimedOutDeliveryReports(cutoffEpochMs: Long): List<MessageRecordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(message: MessageRecordEntity)

    @Update
    suspend fun updateMessage(message: MessageRecordEntity)

    @Query(
        """
        UPDATE messages
        SET dispatchIntentCommitted = 1,
            status = 'submitting',
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE id = :messageId
        """
    )
    suspend fun markDispatchIntentCommitted(messageId: String, updatedAtEpochMs: Long)

    @Query("DELETE FROM messages WHERE source = 'local' AND createdAtEpochMs < :cutoffEpochMs")
    suspend fun pruneLocalMessagesOlderThan(cutoffEpochMs: Long): Int

    @Query("DELETE FROM messages WHERE source = 'remote' AND createdAtEpochMs < :cutoffEpochMs")
    suspend fun pruneRemoteMessagesOlderThan(cutoffEpochMs: Long): Int

    @Query(
        """
        UPDATE messages
        SET recipientE164 = '',
            messageBody = :clearedBody,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE id = :messageId
          AND source = 'remote'
        """
    )
    suspend fun clearRemoteMessageContent(
        messageId: String,
        clearedBody: String,
        updatedAtEpochMs: Long
    )

    @Query("DELETE FROM messages WHERE source = 'local'")
    suspend fun clearLocalMessages(): Int
}

@Dao
interface SegmentOutcomeDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegment(outcome: SegmentOutcomeEntity)

    @Query("SELECT * FROM segment_outcomes WHERE messageId = :messageId ORDER BY partIndex ASC")
    suspend fun getByMessageId(messageId: String): List<SegmentOutcomeEntity>

    @Query("SELECT * FROM segment_outcomes WHERE messageId = :messageId ORDER BY partIndex ASC")
    fun observeByMessageId(messageId: String): Flow<List<SegmentOutcomeEntity>>
}

@Dao
interface MessageTimelineDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: MessageTimelineEventEntity)

    @Query("SELECT * FROM message_timeline_events WHERE messageId = :messageId ORDER BY timestampEpochMs ASC, id ASC")
    fun observeTimeline(messageId: String): Flow<List<MessageTimelineEventEntity>>

    @Query("SELECT * FROM message_timeline_events WHERE messageId = :messageId ORDER BY timestampEpochMs ASC, id ASC")
    suspend fun getTimeline(messageId: String): List<MessageTimelineEventEntity>
}

@Dao
interface PendingRemoteEventDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEvent(event: PendingRemoteEventEntity)

    @Query("SELECT * FROM pending_remote_events WHERE uploaded = 0 ORDER BY createdAtEpochMs ASC")
    suspend fun getPendingUploads(): List<PendingRemoteEventEntity>

    @Query("SELECT COUNT(*) FROM pending_remote_events WHERE uploaded = 0")
    fun observePendingUploadCount(): Flow<Int>

    @Query("SELECT * FROM pending_remote_events WHERE messageId = :messageId ORDER BY createdAtEpochMs ASC")
    fun observeByMessageId(messageId: String): Flow<List<PendingRemoteEventEntity>>

    @Query(
        """
        UPDATE pending_remote_events
        SET uploaded = 1,
            lastAttemptAtEpochMs = :attemptEpochMs,
            lastError = NULL
        WHERE eventId = :eventId
        """
    )
    suspend fun markUploaded(eventId: String, attemptEpochMs: Long)

    @Query(
        """
        UPDATE pending_remote_events
        SET retryCount = retryCount + 1,
            lastAttemptAtEpochMs = :attemptEpochMs,
            lastError = :errorMessage
        WHERE eventId = :eventId
        """
    )
    suspend fun recordUploadFailure(eventId: String, attemptEpochMs: Long, errorMessage: String)

    @Query(
        """
        UPDATE pending_remote_events
        SET uploaded = 1,
            retryCount = retryCount + 1,
            lastAttemptAtEpochMs = :attemptEpochMs,
            lastError = :errorMessage
        WHERE eventId = :eventId
        """
    )
    suspend fun markRejected(eventId: String, attemptEpochMs: Long, errorMessage: String)
}
