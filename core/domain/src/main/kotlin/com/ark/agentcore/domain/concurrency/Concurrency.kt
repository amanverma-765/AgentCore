package com.ark.agentcore.domain.concurrency

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/**
 * Abstraction over coroutine dispatchers for pure Kotlin domain/MVI testability.
 */
interface DispatcherProvider {
    val io: CoroutineDispatcher
    val default: CoroutineDispatcher
    val main: CoroutineDispatcher
}

/**
 * Application-scoped CoroutineScope that survives Activity recreation.
 */
class ApplicationScope(
    delegate: CoroutineScope,
) : CoroutineScope by delegate
