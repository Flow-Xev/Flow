package app.zaid.flow.data.cache

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** What a cached entry is, and how long it counts as fresh. A stale entry is still returned, marked as such. */
enum class CacheType(
    val folder: String,
    val ttlMs: Long,
) {
    HOME(folder = "server_layout", ttlMs = 30 * 60 * 1000L),
}

/** One cached text payload and when it was written. */
data class CacheEntry(
    val value: String,
    val savedAt: Long,
    val isFresh: Boolean,
)

/**
 * A small disk cache for raw server payloads (a browse answer as JSON text), so a screen can paint its
 * last layout at once and refresh behind it. It lives under the app's cache directory, so the system
 * may clear it at any time; a miss is always a normal outcome.
 */
@Singleton
class CacheManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        suspend fun read(
            key: String,
            type: CacheType,
            now: Long = System.currentTimeMillis(),
        ): CacheEntry? =
            withContext(Dispatchers.IO) {
                val file = fileFor(key, type)
                if (!file.isFile) return@withContext null
                runCatching {
                    val savedAt = file.lastModified()
                    CacheEntry(value = file.readText(), savedAt = savedAt, isFresh = now - savedAt <= type.ttlMs)
                }.getOrNull()
            }

        suspend fun write(
            key: String,
            type: CacheType,
            value: String,
        ) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val file = fileFor(key, type)
                    file.parentFile?.mkdirs()
                    // Written beside and renamed, so a reader never sees half a payload.
                    val temp = File(file.parentFile, "${file.name}.${System.nanoTime()}.tmp")
                    temp.writeText(value)
                    if (!temp.renameTo(file)) {
                        file.delete()
                        temp.renameTo(file)
                    }
                }
            }
        }

        suspend fun clear(
            key: String,
            type: CacheType,
        ) {
            withContext(Dispatchers.IO) { fileFor(key, type).delete() }
        }

        private fun fileFor(
            key: String,
            type: CacheType,
        ): File = File(File(context.cacheDir, type.folder), "${key.replace(UNSAFE_KEY_CHARS, "_")}.json")

        private companion object {
            val UNSAFE_KEY_CHARS = Regex("[^A-Za-z0-9_.-]")
        }
    }
