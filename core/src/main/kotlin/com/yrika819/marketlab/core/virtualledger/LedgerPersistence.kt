package com.yrika819.marketlab.core.virtualledger

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

const val LEDGER_SCHEMA_VERSION = 1
const val LEDGER_POLICY_VERSION = "virtual-ledger-v1"

sealed interface LedgerCommitOutcome {
    data class Committed(val revision: Long) : LedgerCommitOutcome
    data class NotCommitted(val reason: String) : LedgerCommitOutcome
    data class Conflict(val expectedRevision: Long?, val actualRevision: Long?) : LedgerCommitOutcome
    data class OutcomeUnknown(val reason: String) : LedgerCommitOutcome
    data class CorruptAccount(val reason: String) : LedgerCommitOutcome
}

class LedgerAccountCreationException(val outcome: LedgerCommitOutcome) :
    IllegalStateException("New virtual account could not be durably created: $outcome")

/** Android implementations enforce account creation or revision-checked update in one DB transaction. */
fun interface LedgerSnapshotCommitter {
    /** A null expected revision means create-only; non-null means compare-and-swap update. */
    fun commit(expectedRevision: Long?, snapshot: LedgerSnapshot): LedgerCommitOutcome
}

object LedgerSnapshotCodec {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = true
        classDiscriminator = "recordType"
        allowStructuredMapKeys = false
    }

    fun encode(snapshot: LedgerSnapshot): String = json.encodeToString(LedgerSnapshot.serializer(), snapshot)

    fun decode(payload: String): LedgerSnapshot = try {
        json.decodeFromString(LedgerSnapshot.serializer(), payload)
    } catch (failure: SerializationException) {
        throw IllegalArgumentException("Persisted virtual ledger snapshot is invalid", failure)
    }
}
