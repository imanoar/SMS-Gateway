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
        val isRefinableUnknown = existingStatus == MessageStatus.UNKNOWN &&
            existing.errorCode in REFINABLE_UNKNOWN_ERROR_CODES
        // Idempotent guard: ignore duplicate sent callbacks for a segment already recorded or non-refinable terminal status
        if ((existingSeg?.sentSuccess == success && existingSeg.sentResultCode == resultCode) ||
            (existingStatus.isTerminal && !isRefinableUnknown)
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
     * Records a temporary/pending carrier delivery status report (e.g., GSM TP-Status 0x20..0x3F).
     * Does NOT finalize the message, does NOT mark delivery unavailable, and does NOT emit `delivered`.
     */
    suspend fun recordSegmentDeliveryPending(
        messageId: String,
        partIndex: Int,
        tpStatus: Int
    ): MessageRecordEntity? {
        val existing = messageDao.getById(messageId) ?: return null
        val existingStatus = MessageStatus.fromWire(existing.status)
        if (existingStatus == MessageStatus.DELIVERED) return existing
        addTimelineEvent(
            messageId = messageId,
            status = existingStatus,
            title = "Segment ${partIndex + 1}/${existing.segmentCount} delivery pending",
            detail = "Carrier reported temporary delivery status (TP-Status=0x%02X); awaiting final report.".format(tpStatus)
        )
        return existing
    }

    /**
     * Records a native SmsManager delivery PendingIntent callback for a specific segment.
     * Marks DELIVERED only when ALL segments confirm delivery.
     * Preserves SENT if delivery reports are unavailable or permanently failed.
     * Allows late delivery callbacks to refine UNKNOWN rows caused by timeout or restart.
     */
    suspend fun recordSegmentDeliveryCallback(
        messageId: String,
        partIndex: Int,
        resultCode: Int,
        delivered: Boolean,
        detailOverride: String? = null
    ): MessageRecordEntity? {
        val existing = messageDao.getById(messageId) ?: return null
        val existingStatus = MessageStatus.fromWire(existing.status)
        val isRefinableUnknown = existingStatus == MessageStatus.UNKNOWN &&
            existing.errorCode in REFINABLE_UNKNOWN_ERROR_CODES
        val now = clock()
        val existingSeg = segmentDao.getByMessageId(messageId).firstOrNull { it.partIndex == partIndex }
        // Idempotent guard: ignore duplicate delivery callbacks or non-refinable terminal states
        if ((existingSeg?.deliveredSuccess == delivered && existingSeg.deliveryResultCode == resultCode) ||
            existingStatus == MessageStatus.DELIVERED ||
            (existingStatus.isTerminal && !isRefinableUnknown)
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
            detail = detailOverride ?: if (delivered) {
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
                    sentParts = existing.sentParts.coerceAtLeast(expectedCount),
                    deliveredParts = deliveredOkCount,
                    deliveredAtEpochMs = now,
                    deliveryConfirmationStatus = DeliveryConfirmationStatus.CONFIRMED.name,
                    errorCode = null,
                    errorMessage = null,
                    updatedAtEpochMs = now
                )
            }
            deliveryFailedCount > 0 -> {
                // Preserve SENT state (or existing non-delivered state) and mark delivery confirmation unavailable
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

    suspend fun markRemoteEventRejected(eventId: String, error: String) {
        pendingEventDao.markRejected(eventId, clock(), error)
    }

    /**
     * Clears sensitive remote message content (`messageBody` and raw `recipientE164`) from Room
     * once a terminal event (`delivered`, `failed`, or `unknown`) has been uploaded to the backend,
     * preserving `maskedRecipient` and the body length.
     */
    suspend fun redactRemoteMessageContentIfTerminal(messageId: String, uploadedStatusWire: String) {
        if (uploadedStatusWire !in TERMINAL_UPLOAD_STATUSES) return
        val existing = messageDao.getById(messageId) ?: return
        if (existing.source != MessageSource.REMOTE.wireValue) return
        if (existing.recipientE164.isEmpty() && existing.messageBody.startsWith(REDACTED_BODY_PREFIX)) return
        val bodyLength = existing.messageBody.length
        messageDao.clearRemoteMessageContent(
            messageId = messageId,
            clearedBody = "$REDACTED_BODY_PREFIX$bodyLength chars]",
            updatedAtEpochMs = clock()
        )
    }

    /**
     * Process-restart crash recovery:
     * Only touches committed SUBMITTING rows that were committed BEFORE [processStartWallTimeMs]
     * AND are older than [timeoutMs] (default 90s), so live in-flight SMS dispatches in the current
     * process are never clobbered while waiting for their native SmsManager sent callback.
     */
    suspend fun recoverInterruptedDispatches(
        processStartWallTimeMs: Long = Long.MAX_VALUE,
        timeoutMs: Long = com.example.domain.SafetyLimits.SUBMISSION_CALLBACK_TIMEOUT_MS
    ): List<MessageRecordEntity> {
        val now = clock()
        val cutoff = now - timeoutMs
        val interrupted = messageDao.getInFlightCommittedMessagesBefore(
            processStartWallMs = processStartWallTimeMs,
            cutoffEpochMs = cutoff
        )
        val recovered = mutableListOf<MessageRecordEntity>()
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
                detail = "App restarted after durable dispatch intent was committed before process start (> ${timeoutMs / 1000}s old). Marked UNKNOWN to prevent duplicate SMS submission."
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

    suspend fun pruneRemoteHistory(retentionDays: Int = com.example.domain.SafetyLimits.REMOTE_HISTORY_RETENTION_DAYS): Int {
        val cutoff = clock() - retentionDays.toLong() * 24L * 60L * 60L * 1000L
        return messageDao.pruneRemoteMessagesOlderThan(cutoff)
    }

    suspend fun clearLocalHistory(): Int = messageDao.clearLocalMessages()

    companion object {
        const val REDACTED_BODY_PREFIX = "[cleared "
        private val TERMINAL_UPLOAD_STATUSES = setOf(
            MessageStatus.DELIVERED.wireValue,
            MessageStatus.FAILED.wireValue,
            MessageStatus.UNKNOWN.wireValue
        )
        private val REFINABLE_UNKNOWN_ERROR_CODES = setOf(
            GatewayErrorCode.CALLBACK_TIMEOUT.wireCode,
            GatewayErrorCode.UNKNOWN_SUBMISSION_OUTCOME.wireCode
        )
    }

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
