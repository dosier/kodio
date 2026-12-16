package space.kodio.core.io.files

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val fileReadDispatcher: CoroutineDispatcher get() = Dispatchers.IO
