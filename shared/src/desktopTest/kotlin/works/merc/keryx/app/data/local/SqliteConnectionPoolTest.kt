package works.merc.keryx.app.data.local

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.Collections
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SqliteConnectionPoolTest {
    private val file = File.createTempFile("keryx-pool-", ".db").apply { deleteOnExit() }
    private val opened: MutableList<Connection> = Collections.synchronizedList(mutableListOf())
    private val pool = SqliteConnectionPool {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").also(opened::add)
    }

    @AfterTest
    fun closeAll() {
        opened.toList().forEach(Connection::close)
        file.delete()
    }

    private fun stillOpen() = opened.toList().count { !it.isClosed }

    private fun <T> use(block: (Connection) -> T): T {
        val connection = pool.acquire()
        try {
            return block(connection)
        } finally {
            pool.release()
        }
    }

    /** Runs [block] on another thread to its end, and rethrows what it threw. */
    private fun <T> onAnotherThread(block: () -> T): T {
        var result: Result<T>? = null
        thread { result = runCatching(block) }.join()
        return result!!.getOrThrow()
    }

    @Test
    fun aReleasedConnectionIsUsedAgainByAnyThread() {
        val first = use { it }
        assertSame(first, use { it })
        assertSame(first, onAnotherThread { use { it } })
        assertEquals(1, opened.size)
    }

    @Test
    fun aConnectionInUseGoesToNoOtherThreadUntilItsLastRelease() {
        val mine = pool.acquire()
        assertSame(mine, pool.acquire(), "the same thread keeps its connection")
        pool.release()
        assertNotSame(mine, onAnotherThread { use { it } }, "still held once")
        pool.release()
        assertSame(mine, onAnotherThread { use { it } })
    }

    @Test
    fun aDiscardedConnectionIsClosedAtItsLastRelease() {
        val failed = pool.acquire()
        pool.acquire()
        pool.discard()
        pool.release()
        assertTrue(!failed.isClosed, "its thread still uses it")
        pool.release()
        assertTrue(failed.isClosed)
        val next = use { it }
        assertNotSame(failed, next)
        assertSame(next, use { it }, "only the failed one is given up")
    }

    @Test
    fun anyNumberIsInUseAtOnceAndOnlyAFewAreKept() {
        val users = MAX_IDLE_CONNECTIONS + 3
        // Passed only once every thread holds a connection, so a pool that made one wait would time out here.
        val allHold = CyclicBarrier(users)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        List(users) {
            thread {
                runCatching { use { allHold.await(30, TimeUnit.SECONDS) } }.onFailure(failures::add)
            }
        }.forEach(Thread::join)
        assertEquals(emptyList(), failures.toList())
        assertEquals(users, opened.toSet().size)
        assertEquals(MAX_IDLE_CONNECTIONS, stillOpen())
    }

    @Test
    fun closingClosesTheIdleOnesNowAndTheOthersOnRelease() {
        val holds = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var inUse: Connection? = null
        val user = thread {
            use {
                inUse = it
                holds.countDown()
                closed.await(30, TimeUnit.SECONDS)
            }
        }
        assertTrue(holds.await(30, TimeUnit.SECONDS))
        val idle = use { it }

        pool.close()

        assertTrue(idle.isClosed)
        assertEquals(false, inUse?.isClosed)
        closed.countDown()
        user.join()
        assertEquals(true, inUse?.isClosed)
        // As without a pool: whatever still runs afterwards gets a connection of its own.
        use { assertTrue(!it.isClosed) }
        assertEquals(0, stillOpen())
    }

    @Test
    fun aConnectionThatCannotBeOpenedLeavesTheThreadWithout() {
        var fails = true
        val flaky = SqliteConnectionPool {
            if (fails) error("cannot open")
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").also(opened::add)
        }
        assertFailsWith<IllegalStateException> { flaky.acquire() }
        assertFailsWith<IllegalStateException>("nothing to release") { flaky.release() }
        fails = false
        assertTrue(!flaky.acquire().isClosed)
        flaky.release()
    }

    @Test
    fun onlyAFileDatabaseIsPooled() {
        for (url in listOf("jdbc:sqlite:", "jdbc:sqlite::memory:", "jdbc:sqlite:file::memory:", "jdbc:sqlite:file:x?mode=memory&cache=shared")) {
            assertNull(SqliteConnectionPool.forFile(url, Properties()), url)
        }
        assertNotNull(SqliteConnectionPool.forFile("jdbc:sqlite:${file.absolutePath}", Properties()))
    }
}
