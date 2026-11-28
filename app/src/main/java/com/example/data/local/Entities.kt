package com.example.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["source", "createdAtEpochMs"]),
        Index(value = ["status"]),
        Index(value = ["jobId"], unique = false)
    ]
)
data class MessageRecordEntity(
    @PrimaryKey val id: String,
    val source: String, // "local" | "remote"
    val jobId: String?,
    val attemptId: String?,
    val recipientE164: String,
    val maskedRecipient: String,
    val messageBody: String,
    val encoding: String, // "GSM-7" | "UCS-2 (Unicode)"
    val segmentCount: Int,
    val mode: String, // "simulation" | "real"
    val simSubscriptionId: Int?,
    val simSlotIndex: Int?,
    val simDisplayName: String?,
    val status: String, // MessageStatus.wireValue
    val dispatchIntentCommitted: Boolean,
    val authorizedUntilEpochMs: Long?,
    val expiresAtEpochMs: Long?,
    val leaseExpiresAtEpochMs: Long?,
    val sentParts: Int,
    val deliveredParts: Int,
    val failedParts: Int,
    val deliveryConfirmationStatus: String, // DeliveryConfirmationStatus.name
    val errorCode: String?,
    val errorMessage: String?,
    val createdAtEpochMs: Long,
    val sentAtEpochMs: Long?,
    val deliveredAtEpochMs: Long?,
    val updatedAtEpochMs: Long
)

@Entity(
    tableName = "segment_outcomes",
    primaryKeys = ["messageId", "partIndex"],
    foreignKeys = [
        ForeignKey(
            entity = MessageRecordEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["messageId"])]
)
data class SegmentOutcomeEntity(
    val messageId: String,
    val partIndex: Int,
    val sentResultCode: Int?,
    val sentSuccess: Boolean?,
    val deliveryResultCode: Int?,
    val deliveredSuccess: Boolean?,
    val updatedAtEpochMs: Long
)

@Entity(
    tableName = "message_timeline_events",
    foreignKeys = [
        ForeignKey(
            entity = MessageRecordEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["messageId", "timestampEpochMs"])]
)
data class MessageTimelineEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: String,
    val status: String,
    val title: String,
    val detail: String,
    val timestampEpochMs: Long
)

@Entity(
    tableName = "pending_remote_events",
    indices = [
        Index(value = ["uploaded", "createdAtEpochMs"]),
        Index(value = ["jobId"])
    ]
)
data class PendingRemoteEventEntity(
    @PrimaryKey val eventId: String,
    val messageId: String,
    val jobId: String,
    val attemptId: String,
    val status: String, // simulated | sent | delivered | failed | unknown
    val sentParts: Int,
    val deliveredParts: Int,
    val failedParts: Int,
    val errorCode: String?,
    val retryCount: Int = 0,
    val lastAttemptAtEpochMs: Long? = null,
    val lastError: String? = null,
    val uploaded: Boolean = false,
    val createdAtEpochMs: Long
)
