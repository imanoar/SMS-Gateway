package com.example.data.local

import com.example.domain.DeliveryConfirmationStatus
import com.example.domain.GatewayErrorCode
import com.example.domain.MessageSource
import com.example.domain.MessageStatus
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

class MessageRepository(
    private val database: AppDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val messageDao = database.messageDao()
    private val segmentDao = database.segmentOutcomeDao()
    private val timelineDao = database.messageTimelineDao()
    private val pendingEventDao = database.pendingRemoteEventDao()

    fun observeLocalMessages(): Flow<List<MessageRecordEntity>> =
        messageDao.observeBySource(MessageSource.LOCAL.wireValue)

    fun observeRemoteMessages(): Flow<List<MessageRecordEntity>> =
        messageDao.observeBySource(MessageSource.REMOTE.wireValue)

    fun observeAllMessages(): Flow<List<MessageRecordEntity>> =
        messageDao.observeAll()

    fun observeMessage(id: String): Flow<MessageRecordEntity?> =
        messageDao.observeById(id)

    fun observeSegments(messageId: String): Flow<List<SegmentOutcomeEntity>> =
        segmentDao.observeByMessageId(messageId)

    fun observeTimeline(messageId: String): Flow<List<MessageTimelineEventEntity>> =
        timelineDao.observeTimeline(messageId)

    fun observeRemoteEventsForMessage(messageId: String): Flow<List<PendingRemoteEventEntity>> =
        pendingEventDao.observeByMessageId(messageId)

    fun observeStatusCounts(): Flow<MessageStatusCounts> =
        messageDao.observeStatusCounts()

    fun observeTodayStatusCounts(): Flow<TodayStatusCounts> =
        messageDao.observeTodayStatusCounts(startOfTodayUtcEpochMs())

    fun observeSimSegmentUsageThisMonth(): Flow<List<SimSegmentUsage>> =
        messageDao.observeSimSegmentUsageSince(startOfMonthUtcEpochMs())

    fun observePendingUploadCount(): Flow<Int> =
        pendingEventDao.observePendingUploadCount()

    fun observeLocalRealAttemptsToday(): Flow<Int> =
        messageDao.observeLocalRealAttemptsSince(startOfTodayUtcEpochMs())

    suspend fun countLocalRealAttemptsToday(): Int =
        messageDao.countLocalRealAttemptsSince(startOfTodayUtcEpochMs())

    suspend fun getById(id: String): MessageRecordEntity? = messageDao.getById(id)

    suspend fun getByJobId(jobId: String): MessageRecordEntity? = messageDao.getByJobId(jobId)

    suspend fun upsertMessage(record: MessageRecordEntity) {
        messageDao.upsertMessage(record)
    }

    suspend fun updateMessage(record: MessageRecordEntity) {
        messageDao.updateMessage(record)
    }

    suspend fun addTimelineEvent(
        messageId: String,
        status: MessageStatus,
        title: String,
        detail: String
    ) {
        if (messageDao.getById(messageId) == null) return
        timelineDao.insertEvent(
            MessageTimelineEventEntity(
                messageId = messageId,
                status = status.wireValue,
                title = title,
                detail = detail,
                timestampEpochMs = clock()
            )
        )
    }

    suspend fun commitDispatchIntent(messageId: String, detail: String) {
        val now = clock()
        messageDao.markDispatchIntentCommitted(messageId, now)
        addTimelineEvent(
            messageId = messageId,
            status = MessageStatus.SUBMITTING,
            title = "Durable dispatch intent committed",
            detail = detail
        )
    }

    suspend fun initializeSegments(messageId: String, segmentCount: Int) {
        val now = clock()
        for (index in 0 until segmentCount) {
            segmentDao.upsertSegment(
                SegmentOutcomeEntity(
                    messageId = messageId,
                    partIndex = index,
                    sentResultCode = null,
                    sentSuccess = null,
                    deliveryResultCode = null,
                    deliveredSuccess = null,
                    updatedAtEpochMs = now
                )
            )
        }
    }

    /**
     * Records a native SmsManager sent callback for a specific segment and computes the
     * truthful aggregate message status.
     * - Marks SENT only after ALL segments succeed.
     * - Marks FAILED only after ALL segments fail.
     * - Marks UNKNOWN if partial/mixed outcomes occur, preventing automatic resend.
     */
    suspend fun recordSegmentSentCallback(
        messageId: String,
        partIndex: Int,
        resultCode: Int,
        success: Boolean,
        errorCode: String?,
        errorMessage: String?
    ): MessageRecordEntity? {
        val existing = messageDao.getById(messageId) ?: return null
        val existingStatus = MessageStatus.fromWire(existing.status)
        val now = clock()
        val existingSeg = segmentDao.getByMessageId(messageId).firstOrNull { it.partIndex == partIndex }
        // Idempotent guard: ignore duplicate sent callbacks for a segment already recorded or already terminal
        if ((existingSeg?.sentSuccess == success && existingSeg.sentResultCode == resultCode) ||
            existingStatus.isTerminal
        ) {
            return existing
        }
        segmentDao.upsertSegment(
            SegmentOutcomeEntity(
                messageId = messageId,
                partIndex = partIndex,
                sentResultCode = resultCode,
                sentSuccess = success,
                deliveryResultCode = existingSeg?.deliveryResultCode,
                deliveredSuccess = existingSeg?.deliveredSuccess,
                updatedAtEpochMs = now
            )
        )

        addTimelineEvent(
            messageId = messageId,
            status = if (success) MessageStatus.SENT else MessageStatus.FAILED,
            title = "Segment ${partIndex + 1}/${existing.segmentCount} sent callback",
            detail = if (success) {
                "Modem/carrier confirmed submission (RESULT_OK)."
            } else {
                errorMessage ?: "Submission failed (code=${errorCode ?: resultCode})."
            }
        )

        val allSegments = segmentDao.getByMessageId(messageId)
        val expectedCount = existing.segmentCount.coerceAtLeast(1)
        val sentOkCount = allSegments.count { it.sentSuccess == true }
        val sentFailCount = allSegments.count { it.sentSuccess == false }
        val resolvedCount = sentOkCount + sentFailCount

        val updated = when {
            resolvedCount < expectedCount -> {
                existing.copy(
                    sentParts = sentOkCount,
                    failedParts = sentFailCount,
                    updatedAtEpochMs = now
                )
            }
            sentOkCount == expectedCount -> {
                existing.copy(
                    status = MessageStatus.SENT.wireValue,
                    sentParts = sentOkCount,
                    failedParts = 0,
                    sentAtEpochMs = existing.sentAtEpochMs ?: now,
                    deliveryConfirmationStatus = if (existing.deliveryConfirmationStatus == DeliveryConfirmationStatus.CONFIRMED.name) {
                        DeliveryConfirmationStatus.CONFIRMED.name
                    } else {
                        DeliveryConfirmationStatus.PENDING.name
                    },
                    errorCode = null,
                    errorMessage = null,
                    updatedAtEpochMs = now
                )
            }
            sentFailCount == expectedCount -> {
                existing.copy(
                    status = MessageStatus.FAILED.wireValue,
                    sentParts = 0,
                    failedParts = sentFailCount,
                    deliveryConfirmationStatus = DeliveryConfirmationStatus.NOT_APPLICABLE.name,
                    errorCode = errorCode ?: GatewayErrorCode.SMS_SEND_FAILED.wireCode,
                    errorMessage = errorMessage ?: GatewayErrorCode.SMS_SEND_FAILED.defaultMessage,
                    updatedAtEpochMs = now
                )
            }
            else -> {
                // Partial multipart outcome: mark UNKNOWN and never auto-retry
                existing.copy(
                    status = MessageStatus.UNKNOWN.wireValue,
                    sentParts = sentOkCount,
                    failedParts = sentFailCount,
                    deliveryConfirmationStatus = DeliveryConfirmationStatus.UNAVAILABLE.name,
                    errorCode = GatewayErrorCode.PARTIAL_MULTIPART_RESULT.wireCode,
                    errorMessage = "Partial multipart outcome ($sentOkCount/$expectedCount sent, $sentFailCount failed). Automatic retry disabled.",
                    updatedAtEpochMs = now
                )
            }
        }

        messageDao.updateMessage(updated)

        if (resolvedCount >= expectedCount) {
            val finalStatus = MessageStatus.fromWire(updated.status)
            addTimelineEvent(
                messageId = messageId,
                status = finalStatus,
                title = "Aggregate sent status: ${finalStatus.wireValue.uppercase()}",
                detail = "Sent parts: ${updated.sentParts}/$expectedCount, Failed parts: ${updated.failedParts}"
            )
            if (updated.source == MessageSource.REMOTE.wireValue && updated.jobId != null && updated.attemptId != null) {
                enqueueRemoteEvent(
                    messageId = updated.id,
                    jobId = updated.jobId,
                    attemptId = updated.attemptId,
                    status = finalStatus,
                    sentParts = updated.sentParts,
                    deliveredParts = updated.deliveredParts,
                    failedParts = updated.failedParts,
                    errorCode = updated.errorCode
                )
            }
        }

        return updated
    }

    /**
     * Records a native SmsManager delivery PendingIntent callback for a specific segment.
     * Marks DELIVERED only when ALL segments confirm delivery.
     * Preserves SENT if delivery reports are unavailable.
     */
    suspend fun recordSegmentDeliveryCallback(
        messageId: String,
        partIndex: Int,
        resultCode: Int,
        delivered: Boolean
    ): MessageRecordEntity? {
        val existing = messageDao.getById(messageId) ?: return null
        val now = clock()
        val existingSeg = segmentDao.getByMessageId(messageId).firstOrNull { it.partIndex == partIndex }
        // Idempotent guard: ignore duplicate delivery callbacks
        if ((existingSeg?.deliveredSuccess == delivered && existingSeg.deliveryResultCode == resultCode) ||
            existing.status == MessageStatus.DELIVERED.wireValue
        ) {
            return existing
        }
        segmentDao.upsertSegment(
            SegmentOutcomeEntity(
                messageId = messageId,
                partIndex = partIndex,
                sentResultCode = existingSeg?.sentResultCode,
                sentSuccess = existingSeg?.sentSuccess,
                deliveryResultCode = resultCode,
                deliveredSuccess = delivered,
                updatedAtEpochMs = now
            )
        )

        addTimelineEvent(
            messageId = messageId,
            status = if (delivered) MessageStatus.DELIVERED else MessageStatus.SENT,
            title = "Segment ${partIndex + 1}/${existing.segmentCount} delivery report",
            detail = if (delivered) {
                "Network confirmed handset delivery."
            } else {
                "Delivery confirmation unavailable or negative (resultCode=$resultCode); sent state preserved."
            }
        )

        val allSegments = segmentDao.getByMessageId(messageId)
        val expectedCount = existing.segmentCount.coerceAtLeast(1)
        val deliveredOkCount = allSegments.count { it.deliveredSuccess == true }
        val deliveryFailedCount = allSegments.count { it.deliveredSuccess == false }

        val updated = when {
            deliveredOkCount == expectedCount -> {
                existing.copy(
                    status = MessageStatus.DELIVERED.wireValue,
                    deliveredParts = deliveredOkCount,
                    deliveredAtEpochMs = now,
                    deliveryConfirmationStatus = DeliveryConfirmationStatus.CONFIRMED.name,
                    updatedAtEpochMs = now
                )
            }
            deliveryFailedCount > 0 -> {
                // Preserve SENT state and mark delivery confirmation unavailable
                existing.copy(
                    deliveredParts = deliveredOkCount,
                    deliveryConfirmationStatus = DeliveryConfirmationStatus.UNAVAILABLE.name,
                    updatedAtEpochMs = now
                )
            }
            else -> {
                existing.copy(
                    deliveredParts = deliveredOkCount,
                    updatedAtEpochMs = now
                )
            }
        }

        messageDao.updateMessage(updated)

        if (deliveredOkCount == expectedCount &&
            updated.source == MessageSource.REMOTE.wireValue &&
            updated.jobId != null &&
            updated.attemptId != null
        ) {
            enqueueRemoteEvent(
                messageId = updated.id,
                jobId = updated.jobId,
                attemptId = updated.attemptId,
                status = MessageStatus.DELIVERED,
                sentParts = updated.sentParts.coerceAtLeast(expectedCount),
                deliveredParts = deliveredOkCount,
                failedParts = updated.failedParts,
                errorCode = null
            )
        }

        return updated
    }

    suspend fun enqueueRemoteEvent(
        messageId: String,
        jobId: String,
        attemptId: String,
        status: MessageStatus,
        sentParts: Int,
        deliveredParts: Int,
        failedParts: Int,
        errorCode: String?
    ): PendingRemoteEventEntity {
        val event = PendingRemoteEventEntity(
            eventId = UUID.randomUUID().toString(),
            messageId = messageId,
            jobId = jobId,
            attemptId = attemptId,
            status = status.wireValue,
            sentParts = sentParts,
            deliveredParts = deliveredParts,
            failedParts = failedParts,
            errorCode = errorCode,
            createdAtEpochMs = clock()
        )
        pendingEventDao.insertEvent(event)
        return event
    }

    suspend fun getPendingRemoteEvents(): List<PendingRemoteEventEntity> =
        pendingEventDao.getPendingUploads()

    suspend fun markRemoteEventUploaded(eventId: String) {
        pendingEventDao.markUploaded(eventId, clock())
    }

    suspend fun recordRemoteEventUploadFailure(eventId: String, error: String) {
        pendingEventDao.recordUploadFailure(eventId, clock(), error)
    }

    /**
     * Process-restart crash recovery:
     * Any message whose durable dispatch-intent marker was committed BEFORE process death
     * and never reached a terminal callback is transitioned to UNKNOWN and NEVER auto-resent.
     */
    suspend fun recoverInterruptedDispatches(): List<MessageRecordEntity> {
        val interrupted = messageDao.getInFlightCommittedMessages()
        val recovered = mutableListOf<MessageRecordEntity>()
        val now = clock()
        for (msg in interrupted) {
            val updated = msg.copy(
                status = MessageStatus.UNKNOWN.wireValue,
                deliveryConfirmationStatus = DeliveryConfirmationStatus.UNAVAILABLE.name,
                errorCode = GatewayErrorCode.UNKNOWN_SUBMISSION_OUTCOME.wireCode,
                errorMessage = GatewayErrorCode.UNKNOWN_SUBMISSION_OUTCOME.defaultMessage,
                updatedAtEpochMs = now
            )
            messageDao.updateMessage(updated)
            addTimelineEvent(
                messageId = updated.id,
                status = MessageStatus.UNKNOWN,
                title = "Process restart recovery",
                detail = "App restarted after durable dispatch intent was committed. Marked UNKNOWN to prevent duplicate SMS submission."
            )
            if (updated.source == MessageSource.REMOTE.wireValue && updated.jobId != null && updated.attemptId != null) {
                enqueueRemoteEvent(
                    messageId = updated.id,
                    jobId = updated.jobId,
                    attemptId = updated.attemptId,
                    status = MessageStatus.UNKNOWN,
                    sentParts = updated.sentParts,
                    deliveredParts = updated.deliveredParts,
                    failedParts = updated.failedParts,
                    errorCode = GatewayErrorCode.UNKNOWN_SUBMISSION_OUTCOME.wireCode
                )
            }
            recovered += updated
        }
        return recovered
    }

    /**
     * Bounded native callback timeout recovery:
     * Transitions committed SUBMITTING messages whose native sent callback never arrived
     * within [timeoutMs] to UNKNOWN (never auto-resent) and enqueues a remote `unknown` event.
     */
    suspend fun resolveTimedOutSubmissions(timeoutMs: Long): List<MessageRecordEntity> {
        val cutoff = clock() - timeoutMs
        val timedOut = messageDao.getTimedOutSubmittingMessages(cutoff)
        val resolved = mutableListOf<MessageRecordEntity>()
        val now = clock()
        for (msg in timedOut) {
            val updated = msg.copy(
                status = MessageStatus.UNKNOWN.wireValue,
                deliveryConfirmationStatus = DeliveryConfirmationStatus.UNAVAILABLE.name,
                errorCode = GatewayErrorCode.CALLBACK_TIMEOUT.wireCode,
                errorMessage = GatewayErrorCode.CALLBACK_TIMEOUT.defaultMessage,
                updatedAtEpochMs = now
            )
            messageDao.updateMessage(updated)
            addTimelineEvent(
                messageId = updated.id,
                status = MessageStatus.UNKNOWN,
                title = "Native sent callback timed out",
                detail = "No SmsManager sent callback arrived within ${timeoutMs / 1000}s. Marked UNKNOWN to prevent duplicate resend."
            )
            if (updated.source == MessageSource.REMOTE.wireValue && updated.jobId != null && updated.attemptId != null) {
                enqueueRemoteEvent(
                    messageId = updated.id,
                    jobId = updated.jobId,
                    attemptId = updated.attemptId,
                    status = MessageStatus.UNKNOWN,
                    sentParts = updated.sentParts,
                    deliveredParts = updated.deliveredParts,
                    failedParts = updated.failedParts,
                    errorCode = GatewayErrorCode.CALLBACK_TIMEOUT.wireCode
                )
            }
            resolved += updated
        }
        return resolved
    }

    /**
     * Marks SENT messages whose carrier delivery report never arrived within timeout
     * as having unavailable delivery confirmation while preserving SENT state.
     */
    suspend fun resolveTimedOutDeliveryReports(timeoutMs: Long): Int {
        val cutoff = clock() - timeoutMs
        val timedOut = messageDao.getTimedOutDeliveryReports(cutoff)
        val now = clock()
        for (msg in timedOut) {
            messageDao.updateMessage(
                msg.copy(
                    deliveryConfirmationStatus = DeliveryConfirmationStatus.UNAVAILABLE.name,
                    updatedAtEpochMs = now
                )
            )
            addTimelineEvent(
                messageId = msg.id,
                status = MessageStatus.SENT,
                title = "Delivery report unavailable",
                detail = "No carrier delivery receipt received within ${timeoutMs / 1000}s. Preserving SENT state."
            )
        }
        return timedOut.size
    }

    suspend fun pruneLocalHistory(retentionDays: Int): Int {
        val cutoff = clock() - retentionDays.toLong() * 24L * 60L * 60L * 1000L
        return messageDao.pruneLocalMessagesOlderThan(cutoff)
    }

    suspend fun clearLocalHistory(): Int = messageDao.clearLocalMessages()

    private fun startOfTodayUtcEpochMs(): Long {
        val nowInstant = Instant.ofEpochMilli(clock())
        val startOfDay = ZonedDateTime.ofInstant(nowInstant, ZoneOffset.UTC)
            .toLocalDate()
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
        return startOfDay.toEpochMilli()
    }

    private fun startOfMonthUtcEpochMs(): Long {
        val nowInstant = Instant.ofEpochMilli(clock())
        val zdt = ZonedDateTime.ofInstant(nowInstant, ZoneOffset.UTC)
        return zdt.withDayOfMonth(1).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }
}
