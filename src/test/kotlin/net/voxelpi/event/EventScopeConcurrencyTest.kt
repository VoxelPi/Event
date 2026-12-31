package net.voxelpi.event

import org.junit.jupiter.api.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.assertEquals

class EventScopeConcurrencyTest {

    @Test
    fun `one unregister removes a connection after repeated and concurrent registrations`() {
        val parent = eventScope()
        val child = eventScope()
        val calls = mutableListOf<String>()
        parent.on<String>(0) { calls.add("parent") }
        child.on<String>(1) { calls.add("child") }

        concurrently({ parent.register(child) }, { parent.register(child) })
        parent.register(child)
        parent.post("attached")
        child.post("attached")
        assertEquals(listOf("parent", "child", "parent", "child"), calls)

        calls.clear()
        parent.unregister(child)
        parent.post("detached")
        child.post("detached")
        assertEquals(listOf("parent", "child"), calls)
    }

    private fun concurrently(vararg workers: () -> Unit) {
        val barrier = CyclicBarrier(workers.size)
        val pool = Executors.newFixedThreadPool(workers.size) { task ->
            Thread(task).apply { isDaemon = true }
        }
        try {
            val futures = workers.map { worker ->
                pool.submit {
                    barrier.await(10, TimeUnit.SECONDS)
                    worker()
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            futures.forEach { it.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `opposing concurrent registrations accept exactly one direction`() {
        val a = eventScope()
        val b = eventScope()
        val rejected = AtomicInteger()

        fun attach(parent: EventScope, child: EventScope) {
            try {
                parent.register(child)
            } catch (_: IllegalArgumentException) {
                rejected.incrementAndGet()
            }
        }
        concurrently({ attach(a, b) }, { attach(b, a) })
        assertEquals(1, rejected.get())
        val listener = a.on<String> { }
        assertEquals(listOf(listener), b.collectiveSubscriptionsForType<String>().toList())
    }

    @Test
    fun `both sides of a split can register listeners in parallel`() {
        val root = eventScope()
        val child = root.createSubScope()
        val leaf = child.createSubScope()
        root.unregister(child)
        val insideRegistration = CyclicBarrier(2)

        fun register(scope: EventScope) {
            // Pause inside the subscription map update until the other graph enters it too.
            val type = object : KType by typeOf<String>() {
                private var first = true

                override fun hashCode(): Int {
                    if (first) {
                        first = false
                        insideRegistration.await(5, TimeUnit.SECONDS)
                    }
                    return 1
                }
            }
            scope.handleEvent<String>(type) { }
        }
        concurrently({ register(root) }, { register(leaf) })
        assertEquals(1, root.collectiveSubscriptions().size)
        assertEquals(1, child.collectiveSubscriptions().size)
    }

    @Test
    fun `independent parents concurrently merge and split a shared component`() {
        val first = eventScope()
        val second = eventScope()
        val shared = eventScope()
        val leaf = shared.createSubScope()
        val calls = mutableListOf<Int>()
        first.on<String>(2) { calls.add(2) }
        second.on<String>(1) { calls.add(1) }

        fun toggle(parent: EventScope) {
            repeat(3000) {
                parent.register(shared)
                parent.unregister(shared)
            }
            parent.register(shared)
        }
        concurrently(
            { toggle(first) },
            { toggle(second) },
            { repeat(3000) { leaf.on<String> { calls.add(-1) }.cancel() } },
            { repeat(3000) { assertEquals(PostResult.Success, leaf.post("race")) } },
        )
        calls.clear()
        leaf.post("both")
        assertEquals(listOf(1, 2), calls)
        first.unregister(shared)
        calls.clear()
        leaf.post("one")
        assertEquals(listOf(1), calls)
        second.unregister(shared)
        calls.clear()
        leaf.post("neither")
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `posting while sibling trackers attach and detach`() {
        val root = eventScope()
        val calls = mutableListOf<Int>()
        val subscriptions = List(3) { root.createSubScope() }
        val trackers = List(3) { index ->
            eventScope().apply { on<String>(index) { calls.add(index) } }
        }
        val workers = trackers.mapIndexed { index, tracker ->
            {
                repeat(3000) {
                    subscriptions[index].register(tracker)
                    subscriptions[index].unregister(tracker)
                }
            }
        }
        concurrently(
            { repeat(3000) { assertEquals(PostResult.Success, root.post("race")) } },
            *workers.toTypedArray(),
        )

        calls.clear()
        root.post("detached")
        assertEquals(emptyList(), calls)
        for (index in trackers.indices.reversed()) subscriptions[index].register(trackers[index])
        root.post("attached")
        assertEquals(listOf(0, 1, 2), calls)
        calls.clear()
        subscriptions[1].unregister(trackers[1])
        root.post("partial")
        assertEquals(listOf(0, 2), calls)
    }

    @Test
    fun `concurrent listener changes preserve shared paths through multiple parents`() {
        val root = eventScope()
        val left = root.createSubScope()
        val right = root.createSubScope()
        val shared = eventScope()
        left.register(shared)
        right.register(shared)
        val calls = mutableListOf<Int>()
        root.on<Any>(1) { calls.add(1) }
        concurrently(
            { repeat(3000) { assertEquals(PostResult.Success, root.post("race")) } },
            {
                repeat(3000) { shared.on<String> { calls.add(-1) }.cancel() }
                shared.on<CharSequence>(2) { calls.add(2) }
            },
            {
                repeat(3000) { shared.on<Any> { calls.add(-2) }.cancel() }
                shared.on<String>(0) { calls.add(0) }
            },
        )

        fun checkBoth(expectedRoot: List<Int>, expectedShared: List<Int>) {
            calls.clear()
            root.post("root")
            assertEquals(expectedRoot, calls)
            calls.clear()
            shared.post("shared")
            assertEquals(expectedShared, calls)
        }
        val all = listOf(0, 1, 2)
        checkBoth(all, all)
        left.unregister(shared)
        checkBoth(all, all)
        right.unregister(shared)
        checkBoth(listOf(1), listOf(0, 2))
    }

    @Test
    fun `callback changes affect nested and later posts but preserve the current snapshot`() {
        val root = eventScope()
        val old = root.createSubScope()
        val replacement = eventScope()
        val calls = mutableListOf<String>()
        old.on<String>(1) { calls.add("old $it") }
        replacement.on<String>(1) { calls.add("new $it") }
        lateinit var self: EventSubscription<String>
        self = root.on<String> {
            calls.add("first $it")
            self.cancel()
            concurrently({
                root.unregister(old)
                root.register(replacement)
            })
            assertEquals(PostResult.Success, root.post("nested"))
        }
        assertEquals(PostResult.Success, root.post("outer"))
        assertEquals(PostResult.Success, root.post("later"))
        assertEquals(listOf("first outer", "new nested", "old outer", "new later"), calls)
    }
}
