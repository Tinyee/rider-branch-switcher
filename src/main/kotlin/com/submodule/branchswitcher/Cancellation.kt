package com.submodule.branchswitcher

import com.intellij.openapi.progress.ProcessCanceledException
import com.submodule.branchswitcher.switch.OperationCancelledException
import kotlinx.coroutines.CancellationException

/**
 * True for every cancellation shape that crosses the plugin's platform boundary:
 * coroutine cancellation, IntelliJ progress cancellation, and the core operation
 * cancellation exception. Call sites can handle cancellation once instead of
 * repeating the same catch for each layer's type.
 */
internal fun Throwable.isOperationCancellation(): Boolean =
    this is CancellationException || this is ProcessCanceledException || this is OperationCancelledException
