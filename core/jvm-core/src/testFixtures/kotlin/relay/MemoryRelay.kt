package relay


private fun hexField(value: String, bytes: Int): Boolean =
    value.length == bytes * 2 && value.all { it in '0'..'9' || it in 'a'..'f' }

private fun validToken(token: String) =
    token.length in 1..2048 && token.all { it in '!'..'~' }

/** In-memory fixture relay applying Stage 2c transfer, queue cap, TTL, dedupe, and revocation rules. */
class MemoryRelay(private val now: () -> Long) {
    private data class Invite(val role: String, val until: Long)
    private data class Queued(val to: String, val signal: Signal, val createdAt: Long, val until: Long)

    private val invites = mutableMapOf<String, Invite>()
    private val roles = mutableMapOf<String, String>()
    private val revoked = mutableSetOf<String>()
    private val credentials = mutableSetOf<String>()
    private val routes = mutableMapOf<Pair<String, String>, Boolean>()
    private val confirmations = mutableMapOf<Pair<String, String>, Confirmation>()
    private val tokens = mutableMapOf<String, String>()
    private val pending = mutableMapOf<String, Queued>()
    private val notices = mutableMapOf<String, MutableList<Control>>()
    private val dedupe = mutableMapOf<Pair<String, String>, Long>()
    val wakes = mutableListOf<Pair<String, String>>()
    private var counter = 0L

    private fun nextId(): String {
        val hex = (++counter).toString(16)
        return hex.padStart(32, '0')
    }

    private fun requireCondition(value: Boolean, status: Int) {
        if (!value) throw RelayHttpError(status)
    }

    fun invitation(role: String): String {
        require(role in setOf("sender", "receiver"))
        val value = nextId().padStart(64, '0')
        invites[value] = Invite(role, now() + 86_400_000L)
        return value
    }

    fun approve(sender: String, receiver: String) {
        val forward = confirmations[sender to receiver]
        val back = confirmations[receiver to sender]
        require(
            roles[sender] == "sender" && roles[receiver] == "receiver" &&
                sender !in revoked && receiver !in revoked &&
                forward != null && back != null && forward.matches(back)
        )
        routes[sender to receiver] = true
    }

    fun notice(owner: String, record: Control) {
        notices.getOrPut(owner) { mutableListOf() }.add(record)
    }

    fun closeWindow(sender: String, receiver: String) {
        if (routes[sender to receiver] != true) return
        val t = now()
        notice(sender, Control(nextId(), "close", receiver, t))
        notice(receiver, Control(nextId(), "close", sender, t))
    }

    fun unpair(sender: String, receiver: String) {
        val hadConfirmations = listOf(sender to receiver, receiver to sender).any { confirmations.remove(it) != null }
        val wasActive = routes[sender to receiver] == true
        if (routes[sender to receiver] == null) return
        if (!hadConfirmations && !wasActive) return
        routes[sender to receiver] = false
        pending.entries.removeIf {
            val from = it.value.signal.metadata.from
            val to = it.value.to
            (from == sender && to == receiver) || (from == receiver && to == sender)
        }
        val t = now()
        notice(sender, Control(nextId(), "peer_revoked", receiver, t))
        notice(receiver, Control(nextId(), "peer_revoked", sender, t))
    }

    fun revoke(targetId: String) {
        if (targetId !in roles || !revoked.add(targetId)) return
        tokens.remove(targetId)
        confirmations.keys.removeIf { it.first == targetId || it.second == targetId }
        pending.entries.removeIf { it.value.signal.metadata.from == targetId || it.value.to == targetId }
        notices.remove(targetId)
        val t = now()
        val peers = routes.keys
            .filter { it.first == targetId || it.second == targetId }
            .map { if (it.first == targetId) it.second else it.first }
            .distinct()
        for (peer in peers) {
            if (peer !in revoked) {
                notice(peer, Control(nextId(), "peer_revoked", targetId, t))
            }
        }
        routes.keys.filter { it.first == targetId || it.second == targetId }.forEach { routes[it] = false }
    }

    fun cleanup() {
        val current = now()
        invites.entries.removeIf { it.value.until <= current }
        pending.entries.removeIf { it.value.until <= current }
        dedupe.entries.removeIf { it.value <= current }
        notices.values.forEach { list -> list.removeIf { current - it.issuedAt >= 86_400_000L } }
    }

    fun pendingCountFor(recipientId: String): Int = pending.values.count { it.to == recipientId }

    private fun linked(from: String, to: String, kind: String): Boolean =
        when (kind) {
            "window" -> routes[to to from] == true
            "msg", "ack" -> routes[from to to] == true
            else -> false
        }

    inner class Client : DeviceApi {
        var id: String? = null
            private set

        private fun who(): String {
            val currentId = id ?: throw RelayHttpError(401)
            if (currentId in revoked) throw RelayHttpError(401)
            return currentId
        }

        override fun enroll(invite: String, credentialHash: String): String {
            require(hexField(invite, 32) && hexField(credentialHash, 32))
            val record = invites[invite] ?: throw RelayHttpError(403)
            requireCondition(now() < record.until && credentials.add(credentialHash), 403)
            invites.remove(invite)
            return nextId().also { roles[it] = record.role; id = it }
        }

        override fun pushToken(token: String) {
            require(validToken(token))
            tokens[who()] = token
        }

        override fun confirm(peerId: String, confirmation: Confirmation) {
            require(
                hexField(peerId, 16) && hexField(confirmation.nonceHash, 32) &&
                    hexField(confirmation.selfFp, 16) && hexField(confirmation.peerFp, 16)
            )
            val owner = who()
            requireCondition(roles[peerId] != null && peerId !in revoked && roles[peerId] != roles[owner], 403)
            val senderId = if (roles[owner] == "sender") owner else peerId
            val receiverId = if (roles[owner] == "receiver") owner else peerId
            routes.putIfAbsent(senderId to receiverId, false)
            val key = owner to peerId
            val prior = confirmations[key]
            if (prior != null) {
                requireCondition(prior == confirmation, 403)
                return
            }
            requireCondition(routes[senderId to receiverId] != true, 403)
            confirmations[key] = confirmation
        }

        override fun list(): MailList {
            val owner = who()
            val t = now()
            val blobs = pending.values.filter {
                it.to == owner &&
                    it.until > t &&
                    it.signal.metadata.from !in revoked &&
                    linked(it.signal.metadata.from, owner, it.signal.metadata.kind)
            }.sortedWith(compareBy({ it.createdAt }, { it.signal.metadata.id }))
                .map { it.signal.metadata }
            val control = notices[owner].orEmpty()
                .filter { t - it.issuedAt < 86_400_000L }
                .sortedWith(compareBy({ it.issuedAt }, { it.id }))
            return MailList(blobs, control)
        }

        override fun fetch(metadata: MailMetadata): Signal {
            val owner = who()
            val t = now()
            val row = pending[metadata.id] ?: throw RelayHttpError(404)
            requireCondition(
                row.to == owner &&
                    row.until > t &&
                    row.signal.metadata == metadata &&
                    metadata.from !in revoked &&
                    linked(metadata.from, owner, metadata.kind),
                404
            )
            return row.signal
        }

        override fun ack(id: String) {
            require(hexField(id, 16))
            val owner = who()
            if (pending[id]?.to == owner) pending.remove(id)
        }

        override fun acknowledge(ids: List<String>) {
            require(ids.size <= 50 && ids.all { hexField(it, 16) })
            val owner = who()
            notices[owner]?.removeIf { it.id in ids }
        }

        override fun send(signal: SignalRequest) {
            val owner = who()
            val t = now()
            requireCondition(roles[signal.to] != null && signal.to !in revoked, 403)
            val expectedOkDirection = if (signal.kind == SignalKind.WINDOW) {
                roles[owner] == "receiver" && roles[signal.to] == "sender"
            } else {
                roles[owner] == "sender" && roles[signal.to] == "receiver"
            }
            requireCondition(expectedOkDirection && linked(owner, signal.to, signal.kind.wire), 403)
            val key = owner to signal.clientMsgId
            if (key in dedupe) return
            requireCondition(pending.values.count { it.to == signal.to } < 200, 429)
            val ttlMs = if (signal.kind == SignalKind.MSG) 3_600_000L else 1_800_000L
            val rowId = nextId()
            val row = Signal(MailMetadata(rowId, owner, signal.kind.wire), signal.blobHex)
            pending[rowId] = Queued(signal.to, row, t, t + ttlMs)
            dedupe[key] = t + 10_800_000L
            tokens[signal.to]?.let { wakes.add(signal.to to it) }
        }
    }
}
