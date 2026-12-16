package space.kodio.core.io.files

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val fileReadDispatcher: CoroutineDispatcher get() = Dispatchers.Default
