package com.yrika819.marketlab.core.virtualledger

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

const val LEDGER_SCHEMA_VERSION = 1
const val LEDGER_POLICY_VERSION = "virtual-ledger-v1"

/** Android implementations commit the journal append and checkpoint in one database transaction. */
fun interface LedgerSnapshotCommitter {
    /** Must return only after the full snapshot and newly appended journal records are durable. */
    fun commit(snapshot: LedgerSnapshot)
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
