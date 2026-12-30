package app.snapshot.worker

import app.snapshot.model.JobStage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Durable record of one queued export, shared by the worker and the queue UI.
 */
data class QueuedJobRecord(
    val jobId: String,
    val workRequestId: String,
    val sourceUri: String,
    val displayName: String,
    val stage: JobStage = JobStage.QUEUED,
    val progress: Float = 0f,
    val etaSeconds: Int? = null,
    val outputUri: String? = null,
    val errorMessage: String? = null,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
) {
    val isTerminal: Boolean
        get() = stage == JobStage.COMPLETED || stage == JobStage.FAILED || stage == JobStage.CANCELLED

    val isActive: Boolean
        get() = !isTerminal
}

/**
 * Pure-Kotlin, zero-dependency persistent job state store.
 *
 * Every mutation serializes the full record list to `<stateFile>.tmp`, fsyncs it, and atomically
 * renames it over the live state file before publishing the new list on [jobs]. No Android APIs
 * are used here, so the store runs identically on ART and on a plain JVM for unit tests.
 */
class JobStateStore(stateDir: File) {
    private val stateDir: File = stateDir
    private val stateFile: File = File(stateDir, STATE_FILE_NAME)
    private val tmpFile: File = File(stateDir, TMP_FILE_NAME)
    private val lock = Any()

    private val _jobs = MutableStateFlow<List<QueuedJobRecord>>(emptyList())
    val jobs: StateFlow<List<QueuedJobRecord>> = _jobs.asStateFlow()

    val persistedFile: File get() = stateFile

    init {
        if (!stateDir.exists()) {
            stateDir.mkdirs()
        }
        _jobs.value = loadFromDisk()
    }

    fun find(jobId: String): QueuedJobRecord? {
        for (record in _jobs.value) {
            if (record.jobId == jobId) return record
        }
        return null
    }

    fun isCancelled(jobId: String): Boolean = find(jobId)?.stage == JobStage.CANCELLED

    fun upsert(record: QueuedJobRecord): QueuedJobRecord {
        synchronized(lock) {
            val current = _jobs.value
            val index = current.indexOfFirst { it.jobId == record.jobId }
            val next = if (index >= 0) {
                current.toMutableList().also { it[index] = record }
            } else {
                current + record
            }
            persistLocked(next)
            _jobs.value = next
        }
        return record
    }

    fun update(jobId: String, transform: (QueuedJobRecord) -> QueuedJobRecord): QueuedJobRecord? {
        synchronized(lock) {
            val current = _jobs.value
            val index = current.indexOfFirst { it.jobId == jobId }
            if (index < 0) return null
            val updated = transform(current[index])
            val next = current.toMutableList().also { it[index] = updated }
            persistLocked(next)
            _jobs.value = next
            return updated
        }
    }

    fun cancel(jobId: String): QueuedJobRecord? = update(jobId) { record ->
        if (record.isTerminal) {
            record
        } else {
            record.copy(
                stage = JobStage.CANCELLED,
                etaSeconds = null,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
        }
    }

    private fun loadFromDisk(): List<QueuedJobRecord> {
        if (!stateFile.isFile) return emptyList()
        return runCatching { decode(stateFile.readText(Charsets.UTF_8)) }.getOrElse { emptyList() }
    }

    private fun persistLocked(records: List<QueuedJobRecord>) {
        if (!stateDir.exists() && !stateDir.mkdirs()) {
            throw IOException("Unable to create job state directory: $stateDir")
        }
        val payload = encode(records).toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(tmpFile).use { out ->
                out.write(payload)
                out.flush()
                out.fd.sync()
            }
            if (!tmpFile.renameTo(stateFile)) {
                if (stateFile.exists() && !stateFile.delete()) {
                    throw IOException("Unable to replace job state file: $stateFile")
                }
                if (!tmpFile.renameTo(stateFile)) {
                    throw IOException("Unable to commit job state file: $stateFile")
                }
            }
        } catch (e: IOException) {
            tmpFile.delete()
            throw e
        }
    }

    private fun encode(records: List<QueuedJobRecord>): String {
        val array = ArrayList<Map<String, Any?>>(records.size)
        for (record in records) {
            array.add(
                linkedMapOf(
                    "jobId" to record.jobId,
                    "workRequestId" to record.workRequestId,
                    "sourceUri" to record.sourceUri,
                    "displayName" to record.displayName,
                    "stage" to record.stage.name,
                    "progress" to record.progress,
                    "etaSeconds" to record.etaSeconds,
                    "outputUri" to record.outputUri,
                    "errorMessage" to record.errorMessage,
                    "createdAtEpochMs" to record.createdAtEpochMs,
                    "updatedAtEpochMs" to record.updatedAtEpochMs,
                )
            )
        }
        return MiniJson.stringify(array)
    }

    private fun decode(text: String): List<QueuedJobRecord> {
        if (text.isBlank()) return emptyList()
        val root = MiniJson.parse(text) as? List<*> ?: return emptyList()
        val records = ArrayList<QueuedJobRecord>(root.size)
        for (item in root) {
            val map = item as? Map<*, *> ?: continue
            val stageName = map.optString("stage") ?: JobStage.QUEUED.name
            val stage = runCatching { JobStage.valueOf(stageName) }.getOrDefault(JobStage.QUEUED)
            records.add(
                QueuedJobRecord(
                    jobId = map.optString("jobId") ?: continue,
                    workRequestId = map.optString("workRequestId") ?: "",
                    sourceUri = map.optString("sourceUri") ?: "",
                    displayName = map.optString("displayName") ?: "clip.mp4",
                    stage = stage,
                    progress = map.optFloat("progress") ?: 0f,
                    etaSeconds = map.optInt("etaSeconds"),
                    outputUri = map.optString("outputUri"),
                    errorMessage = map.optString("errorMessage"),
                    createdAtEpochMs = map.optLong("createdAtEpochMs") ?: 0L,
                    updatedAtEpochMs = map.optLong("updatedAtEpochMs") ?: 0L,
                )
            )
        }
        return records
    }

    companion object {
        const val STATE_FILE_NAME = "jobs.json"
        const val TMP_FILE_NAME = "jobs.json.tmp"
    }
}

/**
 * Minimal, strict JSON encoder/decoder used for both job state and worker request payloads.
 * Pure Kotlin so Android local JVM unit tests never hit stubbed `org.json` methods.
 */
internal object MiniJson {
    fun escape(value: String): String {
        val sb = StringBuilder(value.length + 8)
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun stringify(value: Any?): String = when (value) {
        null -> "null"
        is String -> escape(value)
        is Boolean -> value.toString()
        is Int, is Long -> value.toString()
        is Float -> if (value.isNaN() || value.isInfinite()) "null" else value.toString()
        is Double -> if (value.isNaN() || value.isInfinite()) "null" else value.toString()
        is Map<*, *> -> {
            val sb = StringBuilder("{")
            var first = true
            for ((k, v) in value) {
                if (!first) sb.append(',')
                first = false
                sb.append(escape(k.toString())).append(':').append(stringify(v))
            }
            sb.append('}')
            sb.toString()
        }
        is Iterable<*> -> {
            val sb = StringBuilder("[")
            var first = true
            for (item in value) {
                if (!first) sb.append(',')
                first = false
                sb.append(stringify(item))
            }
            sb.append(']')
            sb.toString()
        }
        else -> escape(value.toString())
    }

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        require(parser.isAtEnd()) { "Trailing characters in JSON at ${parser.position}" }
        return value
    }

    private class Parser(private val text: String) {
        private var pos = 0

        val position: Int get() = pos

        fun isAtEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            require(pos < text.length) { "Unexpected end of JSON" }
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    expect("true")
                    true
                }
                'f' -> {
                    expect("false")
                    false
                }
                'n' -> {
                    expect("null")
                    null
                }
                else -> {
                    require(c == '-' || c.isDigit()) { "Unexpected character '$c' at $pos" }
                    parseNumber()
                }
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect("{")
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(":")
                map[key] = parseValue()
                skipWhitespace()
                when (val c = next()) {
                    ',' -> continue
                    '}' -> return map
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos, got '$c'")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect("[")
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (val c = next()) {
                    ',' -> continue
                    ']' -> return list
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos, got '$c'")
                }
            }
        }

        private fun parseString(): String {
            expect("\"")
            val sb = StringBuilder()
            while (true) {
                require(pos < text.length) { "Unterminated string" }
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < text.length) { "Unterminated escape sequence" }
                        when (val escaped = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= text.length) { "Invalid unicode escape" }
                                val hex = text.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$escaped' at $pos")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            var floating = false
            if (pos < text.length && text[pos] == '.') {
                floating = true
                pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                floating = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            val token = text.substring(start, pos)
            require(token.isNotEmpty() && token != "-") { "Invalid number at $start" }
            return if (floating) token.toDouble() else token.toLong()
        }

        private fun peek(): Char {
            require(pos < text.length) { "Unexpected end of JSON" }
            return text[pos]
        }

        private fun next(): Char {
            require(pos < text.length) { "Unexpected end of JSON" }
            return text[pos++]
        }

        private fun expect(expected: String) {
            require(text.startsWith(expected, pos)) { "Expected '$expected' at $pos" }
            pos += expected.length
        }
    }
}

internal fun Map<*, *>.optString(key: String): String? = this[key] as? String

internal fun Map<*, *>.reqString(key: String): String =
    optString(key) ?: throw IllegalArgumentException("Missing required string '$key'")

internal fun Map<*, *>.optInt(key: String): Int? = (this[key] as? Number)?.toInt()

internal fun Map<*, *>.optLong(key: String): Long? = (this[key] as? Number)?.toLong()

internal fun Map<*, *>.optFloat(key: String): Float? = (this[key] as? Number)?.toFloat()

internal fun Map<*, *>.optBool(key: String): Boolean? = this[key] as? Boolean
