package io.github.loic_fejoz.dtn_android_messenger.data.repository

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import io.github.loic_fejoz.dtn_android_messenger.data.dao.BundleRecordDao
import io.github.loic_fejoz.dtn_android_messenger.data.model.BpsecStatus
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleRecord
import io.github.loic_fejoz.dtn_android_messenger.data.model.BundleState
import io.github.loic_fejoz.dtn_android_messenger.service.DtnEngineService
import io.github.loic_fejoz.dtn_android_messenger.util.PreferencesHelper
import io.github.loic_fejoz.dtn_android_messenger.util.TimeProvider
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class BundleOutboxRepository(
    private val context: Context,
    private val bundleRecordDao: BundleRecordDao,
    private val timeProvider: TimeProvider,
) {
    private val sequenceLock = Any()
    private var lastTimestampMs = 0L
    private var sequenceCounter: Long? = null

    private fun nextSequenceLocked(): Long {
        val current =
            sequenceCounter ?: runCatching {
                PreferencesHelper.getEncryptedSharedPreferences(context).getLong("outbox_seq_counter", 0L)
            }.getOrDefault(0L)
        val seq = current + 1L
        sequenceCounter = seq
        runCatching {
            PreferencesHelper.getEncryptedSharedPreferences(context).edit {
                putLong("outbox_seq_counter", seq)
            }
        }
        return seq
    }

    fun nextSequenceNumber(): Long =
        synchronized(sequenceLock) {
            nextSequenceLocked()
        }

    private fun nextTimestampAndSequence(): Pair<Long, Long> =
        synchronized(sequenceLock) {
            val now = timeProvider.currentTimeMillis()
            val timestamp = maxOf(now, lastTimestampMs)
            lastTimestampMs = timestamp
            Pair(timestamp, nextSequenceLocked())
        }

    suspend fun enqueueTextBundle(
        sourceEid: String,
        destinationEid: String,
        text: String,
        lifetimeMs: Long = BundleRecord.DEFAULT_LIFETIME_MS,
        aprsPath: String? = null,
        sprayQuota: Int? = null,
        sprayMode: Int = io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks.SPRAY_MODE_BINARY,
        attachEmptyTreb: Boolean = false,
    ): BundleRecord {
        val payloadsDir = File(context.filesDir, "payloads")
        if (!payloadsDir.exists()) payloadsDir.mkdirs()

        val bundleId = UUID.randomUUID().toString()
        val payloadFile = File(payloadsDir, "$bundleId.bin")
        FileOutputStream(payloadFile).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
        }
        return enqueuePayloadFile(
            sourceEid = sourceEid,
            destinationEid = destinationEid,
            payloadFile = payloadFile,
            bundleId = bundleId,
            lifetimeMs = lifetimeMs,
            aprsPath = aprsPath,
            sprayQuota = sprayQuota,
            sprayMode = sprayMode,
            attachEmptyTreb = attachEmptyTreb,
        )
    }

    suspend fun enqueuePayloadFile(
        sourceEid: String,
        destinationEid: String,
        payloadFile: File,
        bundleId: String = payloadFile.nameWithoutExtension,
        lifetimeMs: Long = BundleRecord.DEFAULT_LIFETIME_MS,
        aprsPath: String? = null,
        sprayQuota: Int? = null,
        sprayMode: Int = io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks.SPRAY_MODE_BINARY,
        attachEmptyTreb: Boolean = false,
    ): BundleRecord {
        val (timestamp, seq) = nextTimestampAndSequence()
        val trimmedPath = aprsPath?.trim()?.takeIf { it.isNotEmpty() }
        val trajectoryControl =
            trimmedPath?.let {
                io.github.loic_fejoz.dtn_android_messenger.protocol.TrajectoryControl(
                    pathElements = io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks.parseAprsPath(it),
                    activeHopIndex = 0,
                    allowSubstitution = true,
                )
            }
        val validQuota = sprayQuota?.takeIf { it >= 1 }
        val replicationControl =
            validQuota?.let { q ->
                io.github.loic_fejoz.dtn_android_messenger.protocol.ReplicationControl(
                    quota = q,
                    mode = sprayMode,
                    phase =
                        if (q > 1) {
                            io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks.SPRAY_PHASE_DISSEMINATE
                        } else {
                            io.github.loic_fejoz.dtn_android_messenger.protocol.MeshBlocks.SPRAY_PHASE_WAIT
                        },
                )
            }
        val meshRoutingCbor =
            if (trajectoryControl != null || replicationControl != null) {
                io.github.loic_fejoz.dtn_android_messenger.protocol.MeshRoutingData(
                    replicationControl = replicationControl,
                    trajectoryControl = trajectoryControl,
                ).encodeCbor()
            } else {
                null
            }
        val trebCbor =
            if (attachEmptyTreb) {
                io.github.loic_fejoz.dtn_android_messenger.protocol.TrebData().encodeCbor()
            } else {
                null
            }
        val record =
            BundleRecord(
                bundleId = bundleId,
                destinationEid = destinationEid.trim(),
                sourceEid = sourceEid.trim(),
                creationTimestamp = timestamp,
                sequenceNumber = seq,
                lifetimeMs = lifetimeMs,
                payloadFilePath = payloadFile.absolutePath,
                state = BundleState.OUTBOX,
                isRead = true,
                bpsecStatus = BpsecStatus.UNVERIFIED,
                hopCount = 0,
                meshRoutingCbor = meshRoutingCbor,
                sprayQuota = validQuota,
                sprayMode = if (validQuota != null) sprayMode else null,
                trebCbor = trebCbor,
            )
        bundleRecordDao.insert(record)
        return record
    }

    fun triggerQueueFlush() {
        val serviceIntent =
            Intent(context, DtnEngineService::class.java).apply {
                action = "FLUSH_QUEUE"
            }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            Log.e("BundleOutboxRepository", "Failed to start foreground service for flush: ${e.message}")
        }
    }
}
