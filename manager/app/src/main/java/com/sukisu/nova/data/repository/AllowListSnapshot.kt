package com.sukisu.nova.data.repository

import android.util.Base64
import android.util.Log
import com.sukisu.nova.Natives
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * In-memory mirror of the kernel's persistent allow list.
 *
 * The kernel rewrites `/data/adb/ksu/.allowlist` on every profile change
 * (kernel/policy/allowlist.c: do_persistent_allow_list), in the fixed layout
 * documented below. Reading that file once is O(1) syscalls, while the old
 * per-package path issued one KSU_IOCTL_GET_APP_PROFILE per installed app.
 *
 * File layout (FILE_MAGIC 0x7f4b5355, FILE_FORMAT_VERSION 4):
 *   u32 magic, u32 version, then N * struct app_profile.
 *
 * struct app_profile is 784 bytes on aarch64 (uapi/app_profile.h), with the
 * field offsets parsed in [parseRecord]. Any deviation from that shape makes
 * the whole snapshot fail, and callers fall back to the ioctl path.
 */
object AllowListSnapshot {

    private const val TAG = "AllowListSnapshot"
    private const val PATH = "/data/adb/ksu/.allowlist"
    private val MAGIC = 0x7f4b5355.toInt()
    private const val VERSION = 4
    private const val RECORD_SIZE = 784
    private const val MAX_RECORDS = 8192
    private const val ABSENT_STAMP = "0:absent"

    /** Give the kernel's pid-1 task_work a moment to flush after a write. */
    private const val POST_WRITE_DELAY_MS = 120L

    /** Second chance when the stamp has not moved yet (task_work still queued). */
    private const val POST_WRITE_RETRY_MS = 150L

    class Snapshot internal constructor(
        internal val stamp: String,
        private val byUid: Map<Int, Natives.Profile>,
        private val byKey: Map<String, Natives.Profile>,
    ) {
        /** Same resolution rule the kernel uses: key and current uid must agree. */
        fun profileFor(key: String, uid: Int): Natives.Profile? =
            byKey[key]?.takeIf { it.currentUid == uid }

        /**
         * What KSU_IOCTL_GET_APP_PROFILE reports for a package with no entry:
         * root denied, non-root config default, everything else untouched.
         */
        fun defaultProfile(key: String, uid: Int): Natives.Profile = Natives.Profile(
            name = key,
            currentUid = uid,
            allowSu = false,
            nonRootUseDefault = true,
        )

        fun resolve(key: String, uid: Int): Natives.Profile = profileFor(key, uid) ?: defaultProfile(key, uid)

        val size: Int get() = byUid.size
    }

    private val mutex = Mutex()

    @Volatile
    private var cached: Snapshot? = null

    /** Set after a successful write; the next read waits for the kernel flush. */
    @Volatile
    private var dirty = false

    @Volatile
    private var pendingStamp: String? = null

    fun invalidate() {
        pendingStamp = cached?.stamp
        dirty = true
    }

    /**
     * @return the current snapshot, or null when the file cannot be read or parsed
     *         in which case callers must use the ioctl path.
     */
    suspend fun snapshot(force: Boolean = false): Snapshot? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (dirty) {
                delay(POST_WRITE_DELAY_MS)
                dirty = false
            }
            var stamp = readStamp() ?: return@withLock null
            val expected = pendingStamp
            if (expected != null && stamp == expected) {
                // The kernel has not rewritten the file yet; give pid-1 task_work
                // one more window, otherwise we would serve pre-write state.
                delay(POST_WRITE_RETRY_MS)
                stamp = readStamp() ?: return@withLock null
            }
            pendingStamp = null
            val current = cached
            if (!force && current != null && current.stamp == stamp) {
                return@withLock current
            }
            val parsed = runCatching { load(stamp) }
                .onFailure { Log.w(TAG, "snapshot load failed", it) }
                .getOrNull()
            if (parsed != null) {
                cached = parsed
                Log.i(TAG, "snapshot ${parsed.stamp} entries=${parsed.size}")
            }
            parsed
        }
    }

    private val STAMP_RE = Regex("^(\\d+:\\d+|0:absent)$")

    /**
     * The app's libsu shell is `libksubridge.so debug su`, which drains stdin to
     * EOF before running anything, so a long-lived Shell returns empty output for
     * every command. A one-shot `su -c` process behaves normally and still costs
     * a single fork per refresh.
     */
    private fun runRoot(cmd: String): Pair<Int, List<String>> {
        var last: Throwable? = null
        for (binary in arrayOf("su", "/system/bin/su", "/debug_ramdisk/su")) {
            try {
                val process = ProcessBuilder(binary, "-c", cmd)
                    .redirectErrorStream(true)
                    .start()
                process.outputStream.close()
                val lines = process.inputStream.bufferedReader().use { r ->
                    r.readLines()
                }
                return process.waitFor() to lines
            } catch (e: Throwable) {
                last = e
            }
        }
        throw last ?: IllegalStateException("no su binary")
    }

    /**
     * Only the stamp is read on refresh, so the exit code is deliberately not
     * trusted: a non-zero status must not silently disable the fast path. The
     * last line that looks like a stamp wins.
     */
    private fun readStamp(): String? {
        val result = runCatching { runRoot("stat -c '%s:%Y' $PATH") }
            .onFailure { Log.w(TAG, "stamp shell failed", it) }
            .getOrNull() ?: return null
        val (code, lines) = result
        val stamp = lines.asReversed()
            .map { it.trim() }
            .firstOrNull { STAMP_RE.matches(it) }
        if (stamp == null) {
            Log.w(TAG, "stamp unreadable code=$code out=${lines.takeLast(3)}")
            return null
        }
        return stamp
    }

    private fun readBytes(): ByteArray? {
        val result = runCatching { runRoot("base64 $PATH") }
            .onFailure { Log.w(TAG, "read shell failed", it) }
            .getOrNull() ?: return null
        val (code, lines) = result
        val text = lines.joinToString("").filterNot { it.isWhitespace() }
        if (text.isEmpty()) {
            Log.w(TAG, "empty read code=$code")
            return null
        }
        return runCatching { Base64.decode(text, Base64.DEFAULT) }
            .onFailure { Log.w(TAG, "base64 decode failed", it) }
            .getOrNull()
    }

    private fun load(stamp: String): Snapshot? {
        if (stamp == ABSENT_STAMP) {
            return Snapshot(stamp, emptyMap(), emptyMap())
        }
        val bytes = readBytes() ?: return null
        if (bytes.size < 8) return null

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.int != MAGIC) {
            Log.w(TAG, "bad magic")
            return null
        }
        if (buf.int != VERSION) {
            Log.w(TAG, "unsupported format version")
            return null
        }

        val body = bytes.size - 8
        if (body % RECORD_SIZE != 0) {
            Log.w(TAG, "size $body is not a multiple of $RECORD_SIZE")
            return null
        }
        val count = body / RECORD_SIZE
        if (count > MAX_RECORDS) return null

        val byUid = HashMap<Int, Natives.Profile>(count * 2)
        val byKey = HashMap<String, Natives.Profile>(count * 2)
        for (i in 0 until count) {
            val profile = parseRecord(bytes, 8 + i * RECORD_SIZE)
            if (profile == null) {
                Log.w(TAG, "record $i unparsable")
                return null
            }
            byKey[profile.name] = profile
            byUid[profile.currentUid] = profile
        }
        return Snapshot(stamp, byUid, byKey)
    }

    private fun parseRecord(bytes: ByteArray, base: Int): Natives.Profile? {
        if (base + RECORD_SIZE > bytes.size) return null
        // Absolute indexing: every offset below is relative to the record start.
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        if (buf.getInt(base) != VERSION) return null
        val key = readCString(bytes, base + 4, 256) ?: return null
        if (key.isEmpty()) return null
        val currUid = buf.getInt(base + 260)
        if (currUid < 0 || currUid >= 100000) return null
        val allowSu = bytes[base + 264].toInt() != 0
        val useDefault = bytes[base + 272].toInt() != 0

        if (!allowSu) {
            return Natives.Profile(
                name = key,
                currentUid = currUid,
                allowSu = false,
                nonRootUseDefault = useDefault,
                umountModules = bytes[base + 273].toInt() != 0,
            )
        }

        val template = readCString(bytes, base + 273, 256)
        val rootUid = buf.getInt(base + 536)
        val rootGid = buf.getInt(base + 540)
        val groupsCount = buf.getInt(base + 544).coerceIn(0, 32)
        val groups = ArrayList<Int>(groupsCount)
        for (g in 0 until groupsCount) {
            groups.add(buf.getInt(base + 548 + g * 4))
        }

        val effective = buf.getLong(base + 680)
        val capabilities = ArrayList<Int>()
        for (cap in 0 until 64) {
            if (effective and (1L shl cap) != 0L) capabilities.add(cap)
        }

        val domain = readCString(bytes, base + 704, 64) ?: ""
        val namespaces = buf.getInt(base + 768)
        val flags = buf.getLong(base + 776)

        return Natives.Profile(
            name = key,
            currentUid = currUid,
            allowSu = true,
            rootUseDefault = useDefault,
            rootTemplate = template?.takeIf { it.isNotEmpty() },
            uid = rootUid,
            gid = rootGid,
            groups = groups,
            capabilities = capabilities,
            context = domain.ifEmpty { Natives.Profile().context },
            namespace = namespaces,
            flags = flags,
            nonRootUseDefault = true,
        )
    }

    private fun readCString(bytes: ByteArray, offset: Int, length: Int): String? {
        if (offset < 0 || offset + length > bytes.size) return null
        var end = offset
        val limit = offset + length
        while (end < limit && bytes[end].toInt() != 0) {
            val c = bytes[end].toInt() and 0xFF
            if (c < 0x20 || c > 0x7E) return null
            end++
        }
        return String(bytes, offset, end - offset, Charsets.US_ASCII)
    }
}
