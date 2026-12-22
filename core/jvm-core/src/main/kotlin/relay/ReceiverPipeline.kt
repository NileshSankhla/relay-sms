package relay

import java.io.IOException

data class ReceiverSyncResult(
    val delivered: Int,
    val acksAccepted: Int,
    val rejected: Int,
    val sinkFailed: Int,
    val deferred: Int,
    val protocolFailed: Boolean
)

/**
 * Receiver mailbox sync: applies control records durably first, then fetches each blob,
 * verifies & hands accepted message plaintext once to PlaintextSink, persists only replay/ledger state,
 * and acknowledges processed blobs. Relay/network errors remain transient and never trip Protocol.failed.
 */
class ReceiverPipeline(
    private val api: DeviceApi,
    private val protocol: Protocol
) {
    fun sync(sink: PlaintextSink): ReceiverSyncResult = syncWithAcks(null, sink)

    fun syncWithAcks(onAckAccepted: ((MailMetadata) -> Unit)?, sink: PlaintextSink): ReceiverSyncResult {
        if (protocol.isFailed) return ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = true)

        val listing = try {
            api.list()
        } catch (_: RelayHttpError) {
            return ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = protocol.isFailed)
        } catch (_: IOException) {
            return ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = protocol.isFailed)
        }

        // Process and acknowledge control records before evaluating message or ack blobs.
        for (batch in listing.controls.chunked(50)) {
            val applied = batch.filter { protocol.control(it) }.map { it.id }
            if (protocol.isFailed) return ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = true)
            if (applied.isNotEmpty()) {
                try {
                    api.acknowledge(applied)
                } catch (_: RelayHttpError) {
                    return ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = protocol.isFailed)
                } catch (_: IOException) {
                    return ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = protocol.isFailed)
                }
            }
        }

        var delivered = 0
        var acksAccepted = 0
        var rejected = 0
        var sinkFailed = 0
        var deferred = 0

        for (meta in listing.blobs) {
            if (protocol.isFailed) break
            val fetched = try {
                api.fetch(meta)
            } catch (http: RelayHttpError) {
                if (http.status == 404) continue
                deferred++
                continue
            } catch (_: IOException) {
                deferred++
                continue
            }

            val blobBytes = try {
                fetched.blobHex.bytes()
            } catch (_: IllegalArgumentException) {
                rejected++
                tryAck(meta.id)
                continue
            }

            val verificationResult = when (meta.kind) {
                "msg" -> protocol.receiveMessage(blobBytes, sink)
                "ack" -> protocol.verify("ack", blobBytes)
                else -> "family"
            }

            when (verificationResult) {
                "accept" -> {
                    if (meta.kind == "msg") delivered++
                    else if (meta.kind == "ack") {
                        acksAccepted++
                        onAckAccepted?.invoke(meta)
                    }
                    tryAck(meta.id)
                }
                "sink_failed" -> {
                    // F2: Replay record already committed (at-most-once). Ack blob and keep processing remaining blobs.
                    sinkFailed++
                    tryAck(meta.id)
                }
                "storage_or_key" -> {
                    return ReceiverSyncResult(delivered, acksAccepted, rejected, sinkFailed, deferred, protocolFailed = true)
                }
                "clock_or_role", "clock_jump" -> {
                    deferred++
                }
                else -> {
                    rejected++
                    tryAck(meta.id)
                }
            }
        }
        return ReceiverSyncResult(delivered, acksAccepted, rejected, sinkFailed, deferred, protocol.isFailed)
    }

    private fun tryAck(id: String) {
        try {
            api.ack(id)
        } catch (_: RelayHttpError) {
        } catch (_: IOException) {
        }
    }
}
