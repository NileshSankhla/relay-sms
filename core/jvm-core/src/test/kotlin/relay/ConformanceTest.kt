package relay

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

class ConformanceTest {
    private val table: JsonObject by lazy {
        JsonParser.parseString(Files.readString(Path.of(System.getProperty("conformance.path")))).asJsonObject
    }

    private fun hexBlob(firstByte: String, byteLen: Int): String =
        firstByte + "ab".repeat(byteLen - 1)

    private class Harness(var now: Long = 1_700_000_000_000L) {
        val relay = MemoryRelay { now }
        val s = relay.Client()
        val r = relay.Client()
        val r2 = relay.Client()
        val sId = s.enroll(relay.invitation("sender"), "11".repeat(32))
        val rId = r.enroll(relay.invitation("receiver"), "22".repeat(32))
        val r2Id = r2.enroll(relay.invitation("receiver"), "33".repeat(32))
        var seq = 10L

        fun cmid(): String = (++seq).toString(16).padStart(32, '0')
        fun client(name: String) = when (name) {
            "S" -> s
            "R" -> r
            "R2" -> r2
            else -> error("Unknown actor $name")
        }
        fun id(name: String) = when (name) {
            "S" -> sId
            "R" -> rId
            "R2" -> r2Id
            else -> error("Unknown peer $name")
        }
        fun pairApproveSR() {
            r.confirm(sId, Confirmation("aa".repeat(32), "bb".repeat(16), "cc".repeat(16)))
            s.confirm(rId, Confirmation("aa".repeat(32), "cc".repeat(16), "bb".repeat(16)))
            relay.approve(sId, rId)
        }
    }

    @Test fun directionAndRouteConformance() {
        for (entry in table["direction_and_route"].asJsonArray) {
            val row = entry.asJsonObject
            val h = Harness()
            val active = row["route_active"].asBoolean
            if (active) h.pairApproveSR()
            val kind = SignalKind.entries.single { it.wire == row["kind"].asString }
            val req = SignalRequest(h.id(row["to"].asString), kind, h.cmid(), hexBlob("02", row["bytes"].asInt))
            val expected = row["expect_status"].asInt
            val actor = h.client(row["actor"].asString)
            if (expected == 200) {
                actor.send(req)
            } else {
                val err = assertThrows(row["name"].asString, RelayHttpError::class.java) { actor.send(req) }
                assertEquals(row["name"].asString, expected, err.status)
            }
        }
    }

    @Test fun sizeAndFramingConformance() {
        val h = Harness()
        h.pairApproveSR()
        for (entry in table["size_and_framing"].asJsonArray) {
            val row = entry.asJsonObject
            val kind = SignalKind.entries.single { it.wire == row["kind"].asString }
            val blob = hexBlob(row["first_byte"].asString, row["bytes"].asInt)
            val expected = row["expect_status"].asInt
            if (expected == 200) {
                val req = SignalRequest(h.id(row["to"].asString), kind, h.cmid(), blob)
                h.client(row["actor"].asString).send(req)
            } else {
                assertThrows(row["name"].asString, IllegalArgumentException::class.java) {
                    SignalRequest(h.id(row["to"].asString), kind, h.cmid(), blob)
                }
            }
        }
    }

    @Test fun ttlConformance() {
        for (entry in table["ttl"].asJsonArray) {
            val row = entry.asJsonObject
            val h = Harness()
            h.pairApproveSR()
            val kind = SignalKind.entries.single { it.wire == row["kind"].asString }
            val actor = h.client(row["actor"].asString)
            val toId = h.id(row["to"].asString)
            val recipient = h.client(row["to"].asString)
            actor.send(SignalRequest(toId, kind, h.cmid(), hexBlob("02", row["bytes"].asInt)))
            val meta = recipient.list().blobs.single()
            h.now += row["age_ms"].asLong
            assertEquals(row["name"].asString, row["expect_listed"].asBoolean, recipient.list().blobs.any { it.id == meta.id })
            if (row["expect_fetch_status"].asInt == 200) {
                assertEquals(meta, recipient.fetch(meta).metadata)
            } else {
                val err = assertThrows(row["name"].asString, RelayHttpError::class.java) { recipient.fetch(meta) }
                assertEquals(row["name"].asString, row["expect_fetch_status"].asInt, err.status)
            }
        }
    }

    @Test fun queueCapConformance() {
        val spec = table["queue_cap"].asJsonObject
        val cap = spec["cap"].asInt
        val h = Harness()
        h.pairApproveSR()
        repeat(cap) {
            h.s.send(SignalRequest(h.rId, SignalKind.MSG, h.cmid(), hexBlob("02", 218)))
        }
        val err = assertThrows(RelayHttpError::class.java) {
            h.s.send(SignalRequest(h.rId, SignalKind.MSG, h.cmid(), hexBlob("02", 218)))
        }
        assertEquals(spec["at_cap_status"].asInt, err.status)

        if (spec["expired_still_occupies_before_cleanup"].asBoolean) {
            h.now += table["constants"].asJsonObject["msg_ttl_ms"].asLong
            assertTrue(h.r.list().blobs.isEmpty())
            val stillFull = assertThrows(RelayHttpError::class.java) {
                h.s.send(SignalRequest(h.rId, SignalKind.MSG, h.cmid(), hexBlob("02", 218)))
            }
            assertEquals(spec["at_cap_status"].asInt, stillFull.status)
        }
        if (spec["cleanup_or_ack_frees_slot"].asBoolean) {
            h.relay.cleanup()
            h.s.send(SignalRequest(h.rId, SignalKind.MSG, h.cmid(), hexBlob("02", 218)))
            assertEquals(1, h.r.list().blobs.size)
        }
    }

    @Test fun idempotencyConformance() {
        val spec = table["idempotency"].asJsonObject
        val h = Harness()
        val cid = h.cmid()
        val req = SignalRequest(h.rId, SignalKind.MSG, cid, hexBlob("02", 218))
        if (spec["failed_send_leaves_no_dedupe"].asBoolean) {
            assertEquals(403, assertThrows(RelayHttpError::class.java) { h.s.send(req) }.status)
        }
        h.pairApproveSR()
        h.s.send(req)
        h.s.send(req)
        assertEquals(1, h.r.list().blobs.size)
        val meta = h.r.list().blobs.single()
        h.r.ack(meta.id)
        h.s.send(req)
        assertEquals(spec["expect_queued_after_ack_retry"].asInt, h.r.list().blobs.size)
        if (spec["cleanup_after_dedupe_ttl_allows_reuse"].asBoolean) {
            h.now += table["constants"].asJsonObject["dedupe_ttl_ms"].asLong
            h.relay.cleanup()
            h.s.send(req)
            assertEquals(1, h.r.list().blobs.size)
        }
    }

    @Test fun revokeAndUnpairConformance() {
        for (entry in table["revoke_and_unpair"].asJsonArray) {
            val row = entry.asJsonObject
            val h = Harness()
            h.pairApproveSR()
            h.s.send(SignalRequest(h.rId, SignalKind.MSG, h.cmid(), hexBlob("02", 218)))
            h.r.send(SignalRequest(h.sId, SignalKind.WINDOW, h.cmid(), hexBlob("02", 187)))
            if (row["action"].asString == "revoke") {
                val targetId = h.id(row["target"].asString)
                val target = h.client(row["target"].asString)
                val peer = h.client(row["peer"].asString)
                h.relay.revoke(targetId)
                assertEquals(row["target_list_status_after"].asInt, assertThrows(RelayHttpError::class.java) { target.list() }.status)
                val peerList = peer.list()
                assertEquals(row["peer_queued_blobs_after"].asInt, peerList.blobs.size)
                assertTrue(peerList.controls.any { it.type == row["peer_control_type"].asString && it.peer == targetId })
                assertEquals(
                    row["send_after_from_target_status"].asInt,
                    assertThrows(RelayHttpError::class.java) {
                        target.send(SignalRequest(h.id(row["peer"].asString), SignalKind.MSG, h.cmid(), hexBlob("02", 218)))
                    }.status
                )
                assertEquals(
                    row["send_after_to_target_status"].asInt,
                    assertThrows(RelayHttpError::class.java) {
                        peer.send(SignalRequest(targetId, SignalKind.WINDOW, h.cmid(), hexBlob("02", 187)))
                    }.status
                )
            } else {
                h.relay.unpair(h.id(row["sender"].asString), h.id(row["receiver"].asString))
                val sList = h.s.list()
                val rList = h.r.list()
                assertEquals(row["queued_blobs_after"].asInt, sList.blobs.size + rList.blobs.size)
                assertTrue(sList.controls.any { it.type == row["control_type"].asString && it.peer == h.rId })
                assertTrue(rList.controls.any { it.type == row["control_type"].asString && it.peer == h.sId })
                assertEquals(
                    row["send_after_status"].asInt,
                    assertThrows(RelayHttpError::class.java) {
                        h.s.send(SignalRequest(h.rId, SignalKind.MSG, h.cmid(), hexBlob("02", 218)))
                    }.status
                )
            }
        }
    }
}
