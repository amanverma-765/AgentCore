package com.ark.agentcore.domain.concurrency

import kotlinx.coroutines.CoroutineDispatcher

/**
 * Abstraction over coroutine dispatchers for pure Kotlin domain/MVI testability.
 */
interface DispatcherProvider {
    val io: CoroutineDispatcher
    val default: CoroutineDispatcher
    val main: CoroutineDispatcher
}
