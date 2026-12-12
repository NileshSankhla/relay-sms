package relay

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.*
import java.util.Properties

/** The result can escape only after the complete transaction has committed. */
interface StateStore {
    fun <T> atomic(operation: (MutableMap<String,String>) -> T): T
}

/**
 * Partitioned map storing non-outbox keys in [core] and `outbox/` keys in a lazily loaded [outboxLoader] map.
 * Non-outbox key operations (`get`, `put`, `remove`, `containsKey`) never load, verify, or rewrite the outbox file.
 */
class SplitStateMap(
    val core: MutableMap<String, String>,
    private val outboxLoader: () -> MutableMap<String, String>
) : AbstractMutableMap<String, String>() {
    private var loaded = false
    private var outboxInitial: Map<String, String>? = null
    private var outboxMap: MutableMap<String, String>? = null

    val isOutboxLoaded: Boolean get() = loaded
    val outboxInitialSnapshot: Map<String, String>? get() = outboxInitial
    val outboxCurrent: MutableMap<String, String>? get() = outboxMap

    private fun isOutboxKey(key: String): Boolean = key.startsWith("outbox/")

    private fun ensureOutbox(): MutableMap<String, String> {
        if (!loaded) {
            val m = outboxLoader()
            outboxInitial = HashMap(m)
            outboxMap = m
            loaded = true
        }
        return outboxMap!!
    }

    override fun containsKey(key: String): Boolean =
        if (isOutboxKey(key)) ensureOutbox().containsKey(key) else core.containsKey(key)

    override fun get(key: String): String? =
        if (isOutboxKey(key)) ensureOutbox()[key] else core[key]

    override fun put(key: String, value: String): String? =
        if (isOutboxKey(key)) ensureOutbox().put(key, value) else core.put(key, value)

    override fun remove(key: String): String? =
        if (isOutboxKey(key)) ensureOutbox().remove(key) else core.remove(key)

    override fun clear() {
        core.clear()
        ensureOutbox().clear()
    }

    override val size: Int get() = core.size + ensureOutbox().size

    override val entries: MutableSet<MutableMap.MutableEntry<String, String>> =
        object : AbstractMutableSet<MutableMap.MutableEntry<String, String>>() {
            override val size: Int get() = this@SplitStateMap.size

            override fun add(element: MutableMap.MutableEntry<String, String>): Boolean {
                val target = if (isOutboxKey(element.key)) ensureOutbox() else core
                val existed = target[element.key]
                target[element.key] = element.value
                return existed != element.value
            }

            override fun contains(element: MutableMap.MutableEntry<String, String>): Boolean {
                val target = if (isOutboxKey(element.key)) ensureOutbox() else core
                return target.entries.contains(element)
            }

            override fun remove(element: MutableMap.MutableEntry<String, String>): Boolean {
                val target = if (isOutboxKey(element.key)) ensureOutbox() else core
                return target.entries.remove(element)
            }

            override fun clear() = this@SplitStateMap.clear()

            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, String>> =
                object : MutableIterator<MutableMap.MutableEntry<String, String>> {
                    private val coreIt = core.entries.iterator()
                    private var outboxIt: MutableIterator<MutableMap.MutableEntry<String, String>>? = null
                    private var activeOutbox = false

                    private fun ob(): MutableIterator<MutableMap.MutableEntry<String, String>> {
                        if (outboxIt == null) outboxIt = ensureOutbox().entries.iterator()
                        return outboxIt!!
                    }

                    override fun hasNext(): Boolean = coreIt.hasNext() || ob().hasNext()

                    override fun next(): MutableMap.MutableEntry<String, String> =
                        if (coreIt.hasNext()) {
                            activeOutbox = false
                            coreIt.next()
                        } else {
                            activeOutbox = true
                            ob().next()
                        }

                    override fun remove() {
                        if (activeOutbox) ob().remove() else coreIt.remove()
                    }
                }
        }
}

/** Local protocol metadata only. Use a private app directory. Explicit first-time initialization. */
class FileState(directory: Path, initialize: Boolean = false) : StateStore {
    private val dir = directory.toRealPath()
    private val state = dir.resolve("state.properties")
    private val outbox = dir.resolve("outbox.properties")
    private val lock = dir.resolve("state.lock")
    @Volatile private var failed = false
    val isFailed: Boolean get() = failed
    init {
        synchronized(monitor) {
            FileChannel.open(lock,CREATE,WRITE).use { channel -> channel.lock().use {
                if (initialize) {
                    require(!Files.exists(state) && !Files.exists(outbox))
                    saveFile(state, "state-", mapOf("format" to "2"))
                    saveFile(outbox, "outbox-", mapOf("format" to "2"))
                } else require(Files.isRegularFile(state) && Files.isRegularFile(outbox))
            } }
        }
    }
    private fun loadFile(target: Path, requireOutboxKeys: Boolean): MutableMap<String, String> {
        val bytes = Files.readAllBytes(target)
        check(bytes.size > 32)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(bytes,32,bytes.size-32)
        check(java.security.MessageDigest.isEqual(digest.digest(),bytes.copyOf(32)))
        val p = Properties().apply { bytes.inputStream(32,bytes.size-32).use { load(it) } }
        check(p.getProperty("format") == "2")
        val map = LinkedHashMap<String, String>()
        for (name in p.stringPropertyNames()) {
            if (requireOutboxKeys) {
                if (name == "format") continue
                check(name.startsWith("outbox/"))
            } else {
                check(!name.startsWith("outbox/"))
            }
            map[name] = p.getProperty(name)
        }
        return map
    }
    private fun saveFile(target: Path, prefix: String, values: Map<String,String>) {
        val tmp = Files.createTempFile(dir,prefix,".tmp")
        try {
            val payload = java.io.ByteArrayOutputStream().also { stream ->
                Properties().apply { putAll(values) }.store(stream,null)
            }.toByteArray()
            Files.newOutputStream(tmp).use {
                it.write(java.security.MessageDigest.getInstance("SHA-256").digest(payload))
                it.write(payload)
            }
            FileChannel.open(tmp,WRITE).use { it.force(true) }
            Files.move(tmp,target,ATOMIC_MOVE,REPLACE_EXISTING)
            FileChannel.open(dir,READ).use { it.force(true) }
        } finally { Files.deleteIfExists(tmp) }
    }
    override fun <T> atomic(operation: (MutableMap<String,String>) -> T): T = synchronized(monitor) {
        check(!failed)
        try {
            FileChannel.open(lock,CREATE,WRITE).use { channel -> channel.lock().use {
                val corePrev = loadFile(state, requireOutboxKeys = false)
                val coreNext = HashMap(corePrev)
                val view = SplitStateMap(coreNext) { loadFile(outbox, requireOutboxKeys = true) }
                val result = operation(view)
                val outboxChanged = view.isOutboxLoaded && view.outboxInitialSnapshot != view.outboxCurrent
                if (outboxChanged) {
                    val outboxToWrite = HashMap(view.outboxCurrent!!).apply { put("format", "2") }
                    saveFile(outbox, "outbox-", outboxToWrite)
                }
                if (corePrev != coreNext) {
                    saveFile(state, "state-", coreNext)
                }
                result
            } }
        } catch (e: java.io.IOException) { failed = true; throw e }
        catch (e: IllegalStateException) { failed = true; throw e }
    }
    private companion object { val monitor = Any() }
}

data class Grant(val id: String,val sender: String,val receiver: String,val seq: ULong,
                 val issued: Long,val expires: Long,val closed: Long? = null) {
    val isAlwaysOn: Boolean get() = expires == ALWAYS_ON_EXPIRY

    init {
        require(listOf(id,sender,receiver).all { hexField(it,16) } && sender != receiver && seq>0u)
        require(
            issued in 0 until MAX_TIME &&
                expires in 0 until MAX_TIME &&
                ((expires - issued in 1..MAX_TIMED_GRANT_MS) || (expires == ALWAYS_ON_EXPIRY && issued < expires))
        )
        require(closed == null || closed in 0 until MAX_TIME)
    }
    internal fun packed() = listOf(sender,receiver,seq,issued,expires,closed?:"").joinToString(":")
    internal companion object {
        fun unpack(id: String,s: String): Grant {
            val p=s.split(':')
            require(p.size==6)
            return Grant(id,p[0],p[1],p[2].toULong(),p[3].toLong(),p[4].toLong(),p[5].takeIf { it.isNotEmpty() }?.toLong())
        }
    }
}
class GrantLedger(private val store: StateStore) {
    fun record(g: Grant) = store.atomic { recordIn(it,g) }
    fun close(sender: String, now: Long) = store.atomic { closeIn(it,sender,now) }

    internal companion object {
        fun recordIn(state: MutableMap<String,String>, grant: Grant) {
            val key="grant/${grant.id}"
            require(state[key]==null || state[key]==grant.packed())
            val pair="issued/${grant.sender}/${grant.receiver}"
            if (state[key]==null) {
                require(grant.seq > (state[pair]?.toULong() ?: 0uL))
                state[pair]=grant.seq.toString()
            }
            state[key]=grant.packed()
        }

        fun closeIn(state: MutableMap<String,String>, sender: String, now: Long) {
            require(hexField(sender,16) && now in 0 until MAX_TIME)
            state.entries.filter { it.key.startsWith("grant/") }.forEach { entry ->
                val grant=Grant.unpack(entry.key.substringAfter('/'),entry.value)
                if (grant.sender==sender && grant.closed==null && now<=grant.expires) {
                    entry.setValue(grant.copy(closed=now).packed())
                }
            }
        }
    }
    fun purge(now: Long) = store.atomic { s ->
        require(now in 0 until MAX_TIME)
        s.entries.removeIf { (k,v) ->
            when {
                k.startsWith("grant/") -> Grant.unpack(k.substringAfter('/'),v).let {
                    if (it.isAlwaysOn) it.closed?.let { closedAt -> now > closedAt + 1200000 } ?: false
                    else now > maxOf(it.expires,it.closed?:0)+1200000
                }
                k.startsWith("seen/") -> now>v.toLong()
                else -> false
            }
        }
    }
}
const val MAX_TIME = 9007199254740992L
const val ALWAYS_ON_EXPIRY = MAX_TIME - 1L
const val MAX_TIMED_GRANT_MS = 24 * 60 * 60 * 1000L
