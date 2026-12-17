package `in`.relaysms.v2.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidRoleStoreLogicTest {

    @Test
    fun appModeBothStringParsingAndFailClosedDefaults() {
        assertEquals(AppMode.BOTH, AppMode.valueOf("BOTH"))
        assertTrue(AppMode.entries.containsAll(listOf(AppMode.UNCONFIGURED, AppMode.SENDER, AppMode.RECEIVER, AppMode.BOTH)))

        assertEquals(AppMode.BOTH, parsePersistedAppMode("BOTH"))
        assertEquals(AppMode.BOTH, parsePersistedAppMode("  BOTH\n"))
        assertEquals(AppMode.SENDER, parsePersistedAppMode("SENDER"))
        assertEquals(AppMode.RECEIVER, parsePersistedAppMode("RECEIVER"))
        assertEquals(AppMode.UNCONFIGURED, parsePersistedAppMode("UNCONFIGURED"))
        assertEquals(AppMode.UNCONFIGURED, parsePersistedAppMode(""))
        assertEquals(AppMode.UNCONFIGURED, parsePersistedAppMode("both"))
        assertEquals(AppMode.UNCONFIGURED, parsePersistedAppMode("INVALID_MODE"))
    }

    @Test
    fun includesSenderAndIncludesReceiverReflectActiveSlots() {
        assertFalse(AppMode.UNCONFIGURED.includesSender())
        assertFalse(AppMode.UNCONFIGURED.includesReceiver())

        assertTrue(AppMode.SENDER.includesSender())
        assertFalse(AppMode.SENDER.includesReceiver())

        assertFalse(AppMode.RECEIVER.includesSender())
        assertTrue(AppMode.RECEIVER.includesReceiver())

        assertTrue(AppMode.BOTH.includesSender())
        assertTrue(AppMode.BOTH.includesReceiver())
    }

    @Test
    fun withAddedRoleHandlesAllTransitionsCleanly() {
        assertEquals(AppMode.UNCONFIGURED, AppMode.UNCONFIGURED.withAddedRole(AppMode.UNCONFIGURED))
        assertEquals(AppMode.SENDER, AppMode.UNCONFIGURED.withAddedRole(AppMode.SENDER))
        assertEquals(AppMode.RECEIVER, AppMode.UNCONFIGURED.withAddedRole(AppMode.RECEIVER))
        assertEquals(AppMode.BOTH, AppMode.UNCONFIGURED.withAddedRole(AppMode.BOTH))

        assertEquals(AppMode.SENDER, AppMode.SENDER.withAddedRole(AppMode.UNCONFIGURED))
        assertEquals(AppMode.SENDER, AppMode.SENDER.withAddedRole(AppMode.SENDER))
        assertEquals(AppMode.BOTH, AppMode.SENDER.withAddedRole(AppMode.RECEIVER))
        assertEquals(AppMode.BOTH, AppMode.SENDER.withAddedRole(AppMode.BOTH))

        assertEquals(AppMode.RECEIVER, AppMode.RECEIVER.withAddedRole(AppMode.UNCONFIGURED))
        assertEquals(AppMode.BOTH, AppMode.RECEIVER.withAddedRole(AppMode.SENDER))
        assertEquals(AppMode.RECEIVER, AppMode.RECEIVER.withAddedRole(AppMode.RECEIVER))
        assertEquals(AppMode.BOTH, AppMode.RECEIVER.withAddedRole(AppMode.BOTH))

        assertEquals(AppMode.BOTH, AppMode.BOTH.withAddedRole(AppMode.UNCONFIGURED))
        assertEquals(AppMode.BOTH, AppMode.BOTH.withAddedRole(AppMode.SENDER))
        assertEquals(AppMode.BOTH, AppMode.BOTH.withAddedRole(AppMode.RECEIVER))
        assertEquals(AppMode.BOTH, AppMode.BOTH.withAddedRole(AppMode.BOTH))
    }
}
