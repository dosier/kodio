package space.kodio.core.io.files

import kotlinx.coroutines.CoroutineDispatcher

/**
 * Where streamed file reads run: they block on the source while decoding. `Dispatchers.IO` where
 * it exists, `Dispatchers.Default` on the web (single-threaded; sources there are in memory).
 */
internal expect val fileReadDispatcher: CoroutineDispatcher
