package net.voxelpi.event

import net.voxelpi.event.annotation.Subscribe
import java.util.Collections
import java.util.Comparator
import java.util.TreeSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.reflect.KType
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.isSubtypeOf
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.typeOf

private val nextGraphId = AtomicLong()

private class EventScopeGraph {
    val id = nextGraphId.getAndIncrement()
}

internal class EventScopeImpl(
    private val annotatedInstance: Any? = null,
) : EventScope {

    @Volatile
    private var graph = EventScopeGraph()

    // A concurrent merge or split can change the monitor while we wait for it.
    private inline fun <T> withGraphLock(action: () -> T): T {
        while (true) {
            val current = graph
            synchronized(current) {
                if (graph === current) return action()
            }
        }
    }

    private inline fun <T> withBothGraphs(other: EventScopeImpl, action: () -> T): T {
        while (true) {
            val a = graph
            val b = other.graph
            // Always acquire in creation order, even for simultaneous cross-graph attachments.
            synchronized(if (a.id <= b.id) a else b) {
                synchronized(if (a.id <= b.id) b else a) {
                    if (graph === a && other.graph === b) return action()
                }
            }
        }
    }

    /**
     * Finds the scopes that must move together when assigning a graph lock.
     *
     * Searches breadth-first from this scope, following both parent and child links.
     * After a link is removed, another path to [target] may still exist through a shared
     * parent or child. In that case the search stops early and both scopes keep the same lock.
     *
     * The caller must hold this scope's graph lock throughout the search.
     *
     * @param target A distinct scope to check for connectivity with this scope.
     * @return `null` if [target] is reachable, otherwise the entire connected component
     * containing this scope, including this scope itself.
     */
    private fun componentUnlessConnectedTo(target: EventScopeImpl): Set<EventScopeImpl>? {
        if (parentScopes.isEmpty() && subScopes.isEmpty()) {
            return setOf(this)
        }

        val visited = mutableSetOf(this)
        val pending = ArrayDeque<EventScopeImpl>()
        pending.add(this)
        while (pending.isNotEmpty()) {
            val scope = pending.removeFirst()
            if (scope === target) {
                return null
            }
            for (parent in scope.parentScopes) {
                if (visited.add(parent)) {
                    pending.add(parent)
                }
            }
            for (child in scope.subScopes) {
                if (visited.add(child)) {
                    pending.add(child)
                }
            }
        }
        return visited
    }

    private val parentScopes: MutableSet<EventScopeImpl> = linkedSetOf()
    private val subScopes: MutableSet<EventScopeImpl> = linkedSetOf()
    private val subscriptions: SubscriptionsCache = mutableMapOf()

    private val childSubscriptionsCache: SubscriptionsCache = mutableMapOf()
    private val parentSubscriptionsCache: SubscriptionsCache = mutableMapOf()
    private val eventTypeCache = ConcurrentHashMap<KType, List<EventSubscriptionImpl<*>>>()

    /**
     * Returns all subscriptions that should be used by this scope.
     */
    fun subscriptionsForCurrentScope(): List<EventSubscriptionImpl<*>> = withGraphLock {
        val subscriptions = subscriptions.values.flatten().toMutableList()
        subscriptions.addAll(parentSubscriptionsCache.values.flatten())
        subscriptions.addAll(childSubscriptionsCache.values.flatten())
        subscriptions
    }

    /**
     * Returns all subscribes that should be used by the sub scopes.
     */
    fun subscriptionsForSubScopes(): List<EventSubscriptionImpl<*>> = withGraphLock {
        val subscriptions = subscriptions.values.flatten().toMutableList()
        subscriptions.addAll(parentSubscriptionsCache.values.flatten())
        subscriptions
    }

    /**
     * Returns all subscriptions that should be used by the parent scopes.
     */
    fun subscriptionsForParentScope(): List<EventSubscriptionImpl<*>> = withGraphLock {
        val subscriptions = subscriptions.values.flatten().toMutableList()
        subscriptions.addAll(childSubscriptionsCache.values.flatten())
        subscriptions
    }

    override fun subscribedEventTypes(): Set<KType> = withGraphLock {
        val types = subscriptions.keys.toMutableSet()
        types.addAll(childSubscriptionsCache.keys)
        types.addAll(parentSubscriptionsCache.keys)
        types
    }

    /**
     * Returns all subscribed event types that should be seen by the parent scopes.
     */
    fun subscribedEventTypesForParentScope(): Set<KType> = withGraphLock {
        val types = subscriptions.keys.toMutableSet()
        types.addAll(childSubscriptionsCache.keys)
        types
    }

    /**
     * Returns all subscribed event types that should be seen by the child scopes.
     */
    fun subscribedEventTypesForChildScope(): Set<KType> = withGraphLock {
        val types = subscriptions.keys.toMutableSet()
        types.addAll(parentSubscriptionsCache.keys)
        types
    }

    override fun collectiveSubscriptions(): Collection<EventSubscription<*>> {
        return subscriptionsForCurrentScope()
    }

    override fun collectiveSubscriptionsForType(eventType: KType): List<EventSubscriptionImpl<*>> {
        // Published snapshots never change. A racing hit can dispatch the pre-update snapshot.
        return eventTypeCache[eventType] ?: matchingSubscriptions(eventType)
    }

    private fun matchingSubscriptions(eventType: KType): List<EventSubscriptionImpl<*>> = withGraphLock {
        eventTypeCache[eventType]?.let { return it }

        val subscriptions = subscriptionTreeSet()
        subscriptions.addAll(this.subscriptions.filterKeys { type -> eventType.isSubtypeOf(type) }.values.flatten())
        subscriptions.addAll(parentSubscriptionsCache.filterKeys { type -> eventType.isSubtypeOf(type) }.values.flatten())
        subscriptions.addAll(childSubscriptionsCache.filterKeys { type -> eventType.isSubtypeOf(type) }.values.flatten())
        Collections.unmodifiableList(subscriptions.toList()).also { eventTypeCache[eventType] = it }
    }

    @Suppress("UNCHECKED_CAST")
    override fun postEvent(event: Any, eventType: KType): PostResult {
        // Get relevant subscriptions from the cache.
        val eventSubscriptions = collectiveSubscriptionsForType(eventType)

        // Post event to subscribers.
        var exceptions: MutableMap<EventSubscription<*>, Throwable>? = null
        for (subscription in eventSubscriptions) {
            try {
                (subscription as EventSubscriptionImpl<Any>).callback.invoke(event)
            } catch (exception: Exception) {
                if (exceptions == null) {
                    exceptions = mutableMapOf()
                }
                exceptions[subscription] = exception
            }
        }

        // Return result
        return if (exceptions == null) {
            PostResult.Success
        } else {
            PostResult.Failure(exceptions)
        }
    }

    override fun <T : Any> handleEvent(type: KType, postOrder: Int, callback: (T) -> Unit): EventSubscriptionImpl<T> = withGraphLock {
        val subscription = EventSubscriptionImpl(this, type, postOrder, UUID.randomUUID(), callback)

        if (subscription.type in subscriptions) {
            subscriptions[subscription.type]!!.add(subscription)
        } else {
            subscriptions[subscription.type] = sortedSetOf(EventSubscriptionComparator, subscription)
        }
        propagateSubscription(subscription, register = true)

        subscription
    }

    override fun registerAnnotated(instance: Any): EventScope = withGraphLock {
        // Return existing sub scope if the instance was already used to create a sub scope of this scope.
        val existing = annotatedSubScope(instance)
        if (existing != null) {
            return existing
        }

        val typeClass = instance::class
        val scope = EventScopeImpl(instance)

        // Get all functions that are annotated by Subscribe, take one parameter (plus implicit this parameter) and return Unit.
        val functions = typeClass.memberFunctions.filter { function ->
            function.findAnnotation<Subscribe>() != null && function.parameters.size == 2 && function.returnType == typeOf<Unit>()
        }

        // Generate subscriptions
        for (function in functions) {
            val subscription = function.findAnnotation<Subscribe>()!!
            val postOrder = subscription.postOrder
            val type = function.parameters[1].type
            scope.handleEvent<Any>(type, postOrder) { event ->
                val _ = function.call(instance, event)
            }
        }

        // Register scope.
        register(scope)
        scope
    }

    override fun unregisterAnnotated(instance: Any) = withGraphLock {
        val scope = annotatedSubScope(instance) ?: return@withGraphLock
        unregister(scope)
    }

    override fun annotatedSubScope(instance: Any): EventScope? = withGraphLock {
        subScopes.find { it.annotatedInstance === instance }
    }

    /**
     * Unregisters the given [subscription] from this scope.
     */
    fun unregisterSubscription(subscription: EventSubscription<*>) = withGraphLock {
        require(subscription is EventSubscriptionImpl)

        // Unregister subscription.
        subscriptions[subscription.type]?.remove(subscription)
        if (subscriptions[subscription.type]?.isEmpty() == true) {
            subscriptions.remove(subscription.type)
        }

        propagateSubscription(subscription, register = false)
    }

    /**
     * Checks whether adding the given [child] as a child would cause a cycle.
     * Adding a child closes a cycle exactly when it is this scope or one of its ancestors.
     */
    private fun wouldCreateCycle(child: EventScopeImpl): Boolean {
        val visited = mutableSetOf(this)
        val pending = ArrayDeque<EventScopeImpl>()
        pending.add(this)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (current === child) {
                return true
            }
            for (parent in current.parentScopes) {
                if (visited.add(parent)) {
                    pending.add(parent)
                }
            }
        }
        return false
    }

    override fun register(scope: EventScope) {
        require(scope is EventScopeImpl)
        withBothGraphs(scope) {
            if (scope in subScopes) {
                return
            }

            // Merge the graphs if needed.
            if (scope.graph === graph) {
                // Since the graphs are the same, we must check the possibility of a cycle.
                require(!wouldCreateCycle(scope)) { "Registering this scope would create a cycle." }
            } else {
                // A single edge between disconnected graphs cannot create a cycle.
                val component = checkNotNull(scope.componentUnlessConnectedTo(this))
                for (member in component) {
                    member.graph = graph
                }
            }

            // Register connection.
            subScopes.add(scope)
            scope.parentScopes.add(this)

            // Update cache.
            cacheRegisterChildScope(scope)
            scope.cacheRegisterParentScope(this)
        }
    }

    override fun unregister(scope: EventScope) {
        require(scope is EventScopeImpl)
        withGraphLock {
            if (!subScopes.remove(scope)) {
                // Skip if scope was never a subscope.
                return
            }
            scope.parentScopes.remove(this)

            // Update cache.
            cacheUnregisterChildScope(scope)
            scope.cacheUnregisterParentScope(this)

            // Split graphs if needed.
            val detached = scope.componentUnlessConnectedTo(this) ?: return
            val newGraph = EventScopeGraph()
            // Hold both monitors until every member points at the new one.
            synchronized(newGraph) {
                for (member in detached) member.graph = newGraph
            }
        }
    }

    override fun createSubScope(): EventScopeImpl {
        val scope = EventScopeImpl(null)
        register(scope)
        return scope
    }

    /**
     * Updates this scope and each reachable scope once in topological order under the graph lock.
     * Only incoming edges from affected scopes count as dependencies. On removal, every changed
     * branch must finish rebuilding before a shared scope reads its neighbors' caches.
     */
    private inline fun propagate(next: (EventScopeImpl) -> Set<EventScopeImpl>, update: (EventScopeImpl) -> Unit) {
        if (next(this).isEmpty()) {
            update(this)
            return
        }

        val dependencies = hashMapOf<EventScopeImpl, Int>()
        val pending = ArrayDeque<EventScopeImpl>()
        pending.add(this)
        while (pending.isNotEmpty()) {
            for (scope in next(pending.removeFirst())) {
                val count = dependencies[scope] ?: 0
                if (count == 0) {
                    pending.add(scope)
                }
                dependencies[scope] = count + 1
            }
        }

        pending.add(this)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            update(current)
            for (scope in next(current)) {
                val remaining = dependencies.getValue(scope) - 1
                dependencies[scope] = remaining
                if (remaining == 0) {
                    pending.add(scope)
                }
            }
        }
    }

    private fun propagateSubscription(subscription: EventSubscriptionImpl<*>, register: Boolean) {
        fun update(scope: EventScopeImpl, cache: SubscriptionsCache) {
            scope.eventTypeCache.keys.removeAll { it.isSubtypeOf(subscription.type) }
            if (register) {
                cache.getOrPut(subscription.type) { subscriptionTreeSet() }.add(subscription)
            } else {
                val listeners = cache[subscription.type] ?: return
                listeners.remove(subscription)
                if (listeners.isEmpty()) {
                    cache.remove(subscription.type)
                }
            }
        }

        eventTypeCache.keys.removeAll { it.isSubtypeOf(subscription.type) }
        propagate({ it.subScopes }) { scope ->
            if (scope !== this) {
                update(scope, scope.parentSubscriptionsCache)
            }
        }
        propagate({ it.parentScopes }) { scope ->
            if (scope !== this) {
                update(scope, scope.childSubscriptionsCache)
            }
        }
    }

    private fun cacheRegisterParentScope(parentScope: EventScopeImpl) {
        val types = parentScope.subscribedEventTypesForChildScope()
        propagate({ it.subScopes }) { scope ->
            scope.invalidateEventTypes(types)
            scope.parentSubscriptionsCache.mergeAll(parentScope.subscriptions)
            scope.parentSubscriptionsCache.mergeAll(parentScope.parentSubscriptionsCache)
        }
    }

    private fun cacheRegisterChildScope(childScope: EventScopeImpl) {
        val types = childScope.subscribedEventTypesForParentScope()
        propagate({ it.parentScopes }) { scope ->
            scope.invalidateEventTypes(types)
            scope.childSubscriptionsCache.mergeAll(childScope.subscriptions)
            scope.childSubscriptionsCache.mergeAll(childScope.childSubscriptionsCache)
        }
    }

    private fun cacheUnregisterParentScope(parentScope: EventScopeImpl) {
        val types = parentScope.subscribedEventTypesForChildScope()
        propagate({ it.subScopes }) { scope ->
            scope.invalidateEventTypes(types)
            scope.parentSubscriptionsCache.clear()
            for (parent in scope.parentScopes) {
                scope.parentSubscriptionsCache.mergeAll(parent.subscriptions)
                scope.parentSubscriptionsCache.mergeAll(parent.parentSubscriptionsCache)
            }
        }
    }

    private fun cacheUnregisterChildScope(childScope: EventScopeImpl) {
        val types = childScope.subscribedEventTypesForParentScope()
        propagate({ it.parentScopes }) { scope ->
            scope.invalidateEventTypes(types)
            scope.childSubscriptionsCache.clear()
            for (child in scope.subScopes) {
                scope.childSubscriptionsCache.mergeAll(child.subscriptions)
                scope.childSubscriptionsCache.mergeAll(child.childSubscriptionsCache)
            }
        }
    }

    private fun invalidateEventTypes(types: Set<KType>) {
        eventTypeCache.keys.removeAll { eventType -> types.any { eventType.isSubtypeOf(it) } }
    }

    object EventSubscriptionComparator : Comparator<EventSubscriptionImpl<*>> {
        override fun compare(a: EventSubscriptionImpl<*>, b: EventSubscriptionImpl<*>): Int {
            if (a.postOrder != b.postOrder) {
                return a.postOrder.compareTo(b.postOrder)
            }
            return a.uniqueId.compareTo(b.uniqueId)
        }
    }
}

internal fun subscriptionTreeSet(): TreeSet<EventSubscriptionImpl<*>> {
    return sortedSetOf(EventScopeImpl.EventSubscriptionComparator)
}

internal typealias SubscriptionsCache = MutableMap<KType, TreeSet<EventSubscriptionImpl<*>>>

internal fun SubscriptionsCache.mergeAll(cache2: SubscriptionsCache) {
    for ([type, subscriptions] in cache2) {
        if (type in this) {
            this[type]!!.addAll(subscriptions)
        } else {
            val set = subscriptionTreeSet()
            set.addAll(subscriptions)
            this[type] = set
        }
    }
}
