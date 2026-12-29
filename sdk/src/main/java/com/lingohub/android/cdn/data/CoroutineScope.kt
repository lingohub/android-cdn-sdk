package com.lingohub.android.cdn.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

internal interface ICoroutineScope : CoroutineScope {
    fun launch(block: suspend CoroutineScope.() -> Unit): Job
}

/**
 * Runs the SDK's work on the disk. It has a thread of its own, whatever the app runs on [Dispatchers.IO]:
 * lookups wait for the stored release after the app start, and must not take the thread that reads it.
 */
internal val diskDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

internal class LingoHubScope : ICoroutineScope {
    override val coroutineContext: CoroutineContext = Dispatchers.Main
    private val scope = CoroutineScope(Dispatchers.Main)

    override fun launch(block: suspend CoroutineScope.() -> Unit): Job {
        return scope.launch { block.invoke(this) }
    }
}