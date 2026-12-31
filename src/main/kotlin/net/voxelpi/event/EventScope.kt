package net.voxelpi.event

import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * An event scope. Its purpose is to handle the event bus logic.
 * It allows to register event subscribers, sub scopes, and to post events.
 *
 * Posting, changing subscriptions and connecting or disconnecting scopes are thread-safe.
 * Disconnected graphs can be modified independently. Cached posts can proceed during updates.
 * Each post takes an ordered snapshot of matching listeners and invokes them without holding
 * the scope lock. Each matching subscription is invoked once, even when reachable through
 * multiple paths. Changes during dispatch affect subsequent snapshots, including nested posts.
 * Concurrent posts may invoke the same listener concurrently.
 */
public sealed interface EventScope {

    /**
     * Post the given [event] to all subscribers of this event scope and its sub scopes.
     */
    public fun postEvent(event: Any, eventType: KType): PostResult

    /**
     * Registers an event subscription for events of the given [type] with the given [postOrder] and [callback].
     */
    public fun <T : Any> handleEvent(type: KType, postOrder: Int = 0, callback: (T) -> Unit): EventSubscription<T>

    /**
     * Registers the given [scope] as a sub scope.
     * If [scope] is already a direct sub scope, this call has no effect.
     * All events fired in this scope will also be fired in the sub scope.
     *
     * @throws IllegalArgumentException if [scope] is this scope or one of its ancestors as this would cause a cycle.
     */
    public fun register(scope: EventScope)

    /**
     * Unregisters the given [scope] from the sub scopes.
     */
    public fun unregister(scope: EventScope)

    /**
     * Creates a new event scope and registers it is a sub scope.
     */
    public fun createSubScope(): EventScope

    /**
     * Adds all methods of the given [instance] that are annotated with the [net.voxelpi.event.annotation.Subscribe] annotation
     * as event subscriptions to a new sub scope of this scope.
     *
     * Only methods that are annotated with the [net.voxelpi.event.annotation.Subscribe] annotation,
     * take exactly one parameter and return void.
     *
     * Registration uses object identity. Repeated calls with the same instance on this scope
     * reuse its existing sub scope. Distinct instances register independently even if equal.
     *
     * @return the existing or newly created sub scope.
     */
    public fun registerAnnotated(instance: Any): EventScope

    /**
     * Unregisters the sub scope associated with this exact [instance] from this event scope.
     * If this scope has no sub scope that is associated with the given [instance] nothing happens.
     */
    public fun unregisterAnnotated(instance: Any)

    /**
     * Returns the sub scope associated with this exact [instance], or null if no such sub scope exists.
     */
    public fun annotatedSubScope(instance: Any): EventScope?

    /**
     * Returns all event types that have at least one subscription registered in this scope or any of its parent or child scopes.
     */
    public fun subscribedEventTypes(): Set<KType>

    /**
     * Returns the collective event subscriptions of this event scope and its parent/child scopes.
     */
    public fun collectiveSubscriptions(): Collection<EventSubscription<*>>

    /**
     * Returns the collective event subscriptions of this event scope and its parent/child scope,
     * that listen to events of the given [eventType].
     */
    public fun collectiveSubscriptionsForType(eventType: KType): Collection<EventSubscription<*>>
}

/**
 * Creates a new event scope.
 */
public fun eventScope(): EventScope {
    return EventScopeImpl(null)
}

/**
 * Post the given [event] to all subscribers of this event scope and its sub scopes.
 */
public inline fun <reified T : Any> EventScope.post(event: T): PostResult {
    return postEvent(event, typeOf<T>())
}

/**
 * Registers an event subscription for events of the given type [T] with the given [postOrder] and [callback].
 */
public inline fun <reified T : Any> EventScope.on(postOrder: Int = 0, noinline callback: (T) -> Unit): EventSubscription<T> {
    return handleEvent(typeOf<T>(), postOrder, callback)
}

/**
 * Returns the collective event subscriptions of this event scope and its parent/child scope,
 * that listen to events of the given type [T].
 */
public inline fun <reified T : Any> EventScope.collectiveSubscriptionsForType(): Collection<EventSubscription<*>> {
    return collectiveSubscriptionsForType(typeOf<T>())
}
