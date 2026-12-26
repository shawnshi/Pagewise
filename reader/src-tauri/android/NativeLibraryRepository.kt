package io.pagewise.reader

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/** Management-only seam. Reader/import/TTS owners and physical document files are untouched. */
internal class NativeLibraryRepository(
    context: Context,
) : Closeable {
    private val database: SQLiteDatabase
    private val directory: File
    private var closed = false

    init {
        var opened: SQLiteDatabase? = null
        try {
            val root =
                context
                    .getSharedPreferences("pagewise-native-state-location", Context.MODE_PRIVATE)
                    .getString("root", null) ?: fail("migration_not_initialized")
            if (root.startsWith("content:") || (root.isNotEmpty() && !File(root).isAbsolute)) fail("unsupported_library_root")
            directory = (if (root.isEmpty()) context.dataDir else File(root)).canonicalFile
            if (!directory.isDirectory) fail("library_root_unavailable")
            val file = CanonicalDatabase.resolveDatabaseFile(directory)
            if (!file.isFile) fail("library_database_missing")
            opened = CanonicalDatabase.open(file)
            database = opened
            runCatching {
                database.execSQL("CREATE INDEX IF NOT EXISTS idx_books_kind ON books(kind)")
                database.execSQL("CREATE INDEX IF NOT EXISTS idx_books_reading_status ON books(reading_status)")
                database.execSQL("CREATE INDEX IF NOT EXISTS idx_books_source_ref ON books(source_ref)")
                database.execSQL("CREATE INDEX IF NOT EXISTS idx_annotations_book_created ON annotations(book_id, created_at DESC)")
            }
            ensureAdditiveSchema()
            ensureFtsIndexes()
            for ((table, fields) in SCHEMA) {
                val info = rows("PRAGMA table_info($table)")
                if (!info.map { it["name"] }.containsAll(fields)) fail("library_schema_mismatch")
                val primary = info.filter { it["pk"] != "0" }.map { it["name"] }.toSet()
                val expectedPrimary =
                    when (table) {
                        "booklist_items" -> setOf("booklist_id", "book_id")
                        "native_core_reading" -> setOf("key")
                        "native_core_hashes" -> setOf("book_id")
                        else -> setOf("id")
                    }
                if (primary != expectedPrimary) fail("library_schema_mismatch")
            }
            requireReady()
            val settings =
                JSONObject(
                    rows("SELECT json FROM native_core_settings WHERE id=1").singleOrNull()?.get("json") ?: fail("canonical_state_missing"),
                )
            val configured = if (settings.has("libraryRoot")) text(settings, "libraryRoot", 4096) else ""
            if (configured.startsWith("content:") ||
                (configured.isNotEmpty() && !File(configured).isAbsolute)
            ) {
                fail("unsupported_library_root")
            }
            val expected = (if (configured.isEmpty()) context.dataDir else File(configured)).canonicalFile
            if (expected != directory) fail("library_root_conflict")
        } catch (error: CanonicalDatabaseFailure) {
            opened?.close()
            throw error
        } catch (error: NativeStateFailure) {
            opened?.close()
            throw error
        } catch (error: SQLiteException) {
            opened?.close()
            throw NativeStateFailure("database_error")
        } catch (error: JSONException) {
            opened?.close()
            throw NativeStateFailure("library_schema_mismatch")
        } catch (error: IOException) {
            opened?.close()
            throw NativeStateFailure("library_root_unavailable")
        } catch (error: SecurityException) {
            opened?.close()
            throw NativeStateFailure("permission_denied")
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        try {
            database.close()
            closed = true
        } catch (error: SQLiteException) {
            fail("database_error")
        }
    }

    @Volatile
    private var readyVerified = false
    @Volatile
    private var booksFtsMode: String = "none"
    @Volatile
    private var annotationsFtsMode: String = "none"
    @Volatile
    private var knowledgeFtsMode: String = "none"
    private val selectionTokens = LinkedHashMap<String, Pair<List<String>, Long>>()

    private fun ensureAdditiveSchema() {
        runCatching {
            val cols = rows("PRAGMA table_info(books)").map { it["name"] }.toSet()
            if ("hidden_at" !in cols) {
                database.execSQL("ALTER TABLE books ADD COLUMN hidden_at INTEGER")
            }
        }
        runCatching {
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS native_core_kv (" +
                    "key TEXT PRIMARY KEY, " +
                    "json TEXT NOT NULL)",
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS ai_artifacts (" +
                    "id TEXT PRIMARY KEY, " +
                    "book_id TEXT NOT NULL, " +
                    "kind TEXT NOT NULL, " +
                    "scope_key TEXT NOT NULL, " +
                    "title TEXT NOT NULL DEFAULT '', " +
                    "content TEXT NOT NULL, " +
                    "citations_json TEXT NOT NULL DEFAULT '[]', " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)",
            )
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_ai_artifacts_book ON ai_artifacts(book_id, updated_at DESC)")
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS book_chunks (" +
                    "id TEXT PRIMARY KEY, " +
                    "book_id TEXT NOT NULL, " +
                    "spine_index INTEGER NOT NULL DEFAULT 0, " +
                    "block_index INTEGER NOT NULL DEFAULT 0, " +
                    "page_number INTEGER NOT NULL DEFAULT 0, " +
                    "chapter TEXT NOT NULL DEFAULT '', " +
                    "locator TEXT NOT NULL DEFAULT '', " +
                    "text TEXT NOT NULL, " +
                    "char_hash TEXT NOT NULL DEFAULT '', " +
                    "updated_at INTEGER NOT NULL)",
            )
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_book_chunks_book ON book_chunks(book_id, spine_index, block_index)")
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS ai_task_queue (" +
                    "id TEXT PRIMARY KEY, " +
                    "book_id TEXT NOT NULL, " +
                    "kind TEXT NOT NULL, " +
                    "payload_json TEXT NOT NULL, " +
                    "status TEXT NOT NULL DEFAULT 'pending', " +
                    "error_msg TEXT NOT NULL DEFAULT '', " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)",
            )
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_ai_task_queue_status ON ai_task_queue(status, created_at)",
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS srs_cards (" +
                    "id TEXT PRIMARY KEY, " +
                    "book_id TEXT NOT NULL, " +
                    "front TEXT NOT NULL, " +
                    "back TEXT NOT NULL, " +
                    "locator TEXT NOT NULL DEFAULT '', " +
                    "stability REAL NOT NULL DEFAULT 1.0, " +
                    "difficulty REAL NOT NULL DEFAULT 5.0, " +
                    "reps INTEGER NOT NULL DEFAULT 0, " +
                    "lapses INTEGER NOT NULL DEFAULT 0, " +
                    "due_at INTEGER NOT NULL, " +
                    "last_review_at INTEGER NOT NULL DEFAULT 0, " +
                    "updated_at INTEGER NOT NULL)",
            )
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_srs_cards_due ON srs_cards(due_at, updated_at DESC)")
        }
    }

    private fun ensureFtsIndexes() {
        if (fts5Probed && !fts5Supported) {
            booksFtsMode = "none"
            annotationsFtsMode = "none"
            knowledgeFtsMode = "none"
            return
        }
        val (booksMode, booksCreated) =
            tryCreateFts(
                table = "books_fts",
                trigramSql = "CREATE VIRTUAL TABLE IF NOT EXISTS books_fts USING fts5(title, author, tags, publisher, content='books', content_rowid='rowid', tokenize='trigram')",
                unicodeSql = "CREATE VIRTUAL TABLE IF NOT EXISTS books_fts USING fts5(title, author, tags, publisher, content='books', content_rowid='rowid', tokenize='unicode61')",
            )
        booksFtsMode = booksMode
        if (booksFtsMode == "none") {
            fts5Supported = false
            fts5Probed = true
            annotationsFtsMode = "none"
            knowledgeFtsMode = "none"
            return
        }
        fts5Supported = true
        fts5Probed = true
        if (booksFtsMode != "none") {
            runCatching {
                if (booksCreated) {
                    database.execSQL("INSERT INTO books_fts(books_fts) VALUES('rebuild')")
                }
                database.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS books_fts_ai AFTER INSERT ON books BEGIN " +
                        "INSERT INTO books_fts(rowid, title, author, tags, publisher) VALUES (new.rowid, new.title, new.author, new.tags, COALESCE(new.publisher, '')); END",
                )
                database.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS books_fts_ad AFTER DELETE ON books BEGIN " +
                        "INSERT INTO books_fts(books_fts, rowid, title, author, tags, publisher) VALUES ('delete', old.rowid, old.title, old.author, old.tags, COALESCE(old.publisher, '')); END",
                )
                database.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS books_fts_au AFTER UPDATE OF title, author, tags, publisher ON books BEGIN " +
                        "INSERT INTO books_fts(books_fts, rowid, title, author, tags, publisher) VALUES ('delete', old.rowid, old.title, old.author, old.tags, COALESCE(old.publisher, '')); " +
                        "INSERT INTO books_fts(rowid, title, author, tags, publisher) VALUES (new.rowid, new.title, new.author, new.tags, COALESCE(new.publisher, '')); END",
                )
            }
        }
        val (annsMode, annsCreated) =
            tryCreateFts(
                table = "annotations_fts",
                trigramSql = "CREATE VIRTUAL TABLE IF NOT EXISTS annotations_fts USING fts5(text, note, content='annotations', content_rowid='rowid', tokenize='trigram')",
                unicodeSql = "CREATE VIRTUAL TABLE IF NOT EXISTS annotations_fts USING fts5(text, note, content='annotations', content_rowid='rowid', tokenize='unicode61')",
            )
        annotationsFtsMode = annsMode
        if (annotationsFtsMode != "none") {
            runCatching {
                if (annsCreated) {
                    database.execSQL("INSERT INTO annotations_fts(annotations_fts) VALUES('rebuild')")
                }
                database.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS annotations_fts_ai AFTER INSERT ON annotations BEGIN " +
                        "INSERT INTO annotations_fts(rowid, text, note) VALUES (new.rowid, COALESCE(new.text, ''), COALESCE(new.note, '')); END",
                )
                database.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS annotations_fts_ad AFTER DELETE ON annotations BEGIN " +
                        "INSERT INTO annotations_fts(annotations_fts, rowid, text, note) VALUES ('delete', old.rowid, COALESCE(old.text, ''), COALESCE(old.note, '')); END",
                )
                database.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS annotations_fts_au AFTER UPDATE OF text, note ON annotations BEGIN " +
                        "INSERT INTO annotations_fts(annotations_fts, rowid, text, note) VALUES ('delete', old.rowid, COALESCE(old.text, ''), COALESCE(old.note, '')); " +
                        "INSERT INTO annotations_fts(rowid, text, note) VALUES (new.rowid, COALESCE(new.text, ''), COALESCE(new.note, '')); END",
                )
            }
        }
        knowledgeFtsMode =
            tryCreateFts(
                table = "knowledge_fts",
                trigramSql = "CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_fts USING fts5(kind UNINDEXED, ref_id UNINDEXED, book_id UNINDEXED, title, body, anchor UNINDEXED, tokenize='trigram')",
                unicodeSql = "CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_fts USING fts5(kind UNINDEXED, ref_id UNINDEXED, book_id UNINDEXED, title, body, anchor UNINDEXED, tokenize='unicode61')",
            ).first
    }

    private fun tryCreateFts(
        table: String,
        trigramSql: String,
        unicodeSql: String,
    ): Pair<String, Boolean> {
        val exists =
            runCatching {
                rows("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", listOf(table)).singleOrNull()?.get("sql")
            }.getOrNull()
        if (!exists.isNullOrBlank()) {
            return (if (exists.contains("trigram", ignoreCase = true)) "trigram" else "unicode61") to false
        }
        if (runCatching { database.execSQL(trigramSql) }.isSuccess) return "trigram" to true
        if (runCatching { database.execSQL(unicodeSql) }.isSuccess) return "unicode61" to true
        return "none" to false
    }

    private fun ftsMatchToken(raw: String): String = "\"" + raw.replace("\"", "\"\"") + "\""

    private fun ftsBookRowIds(
        query: String,
        mode: String,
    ): Set<String>? {
        if (mode == "none") return null
        val terms = query.split(' ').filter { it.isNotEmpty() }
        if (terms.isEmpty()) return null
        if (mode == "trigram" && terms.any { it.length < 3 }) return null
        val matchExpr = terms.joinToString(" ") { ftsMatchToken(it) }
        return runCatching {
            rows("SELECT b.id FROM books_fts f JOIN books b ON b.rowid = f.rowid WHERE books_fts MATCH ?", listOf(matchExpr))
                .mapNotNull { it["id"] }
                .toSet()
        }.getOrNull()
    }

    private fun ftsAnnotationRowIds(
        query: String,
        mode: String,
    ): Set<String>? {
        if (mode == "none") return null
        val terms = query.split(' ').filter { it.isNotEmpty() }
        if (terms.isEmpty()) return null
        if (mode == "trigram" && terms.any { it.length < 3 }) return null
        val matchExpr = terms.joinToString(" ") { ftsMatchToken(it) }
        return runCatching {
            rows("SELECT a.id FROM annotations_fts f JOIN annotations a ON a.rowid = f.rowid WHERE annotations_fts MATCH ?", listOf(matchExpr))
                .mapNotNull { it["id"] }
                .toSet()
        }.getOrNull()
    }

    private fun requireReadyCached() {
        if (!readyVerified) {
            requireReady()
            readyVerified = true
        }
    }

    @Synchronized
    fun command(
        action: String,
        payload: JSONObject,
    ): JSONObject {
        try {
            if (closed) fail("repository_closed")
            if (payload.toString().toByteArray(Charsets.UTF_8).size > 2 * 1024 * 1024) fail("resource_limit")
            requireReadyCached()
            return when (action) {
                "books" -> {
                    books(payload)
                }

                "page" -> {
                    libraryPage(payload)
                }

                "bookInfo" -> {
                    bookInfo(payload.getString("bookId"))
                }

                "sessionGet" -> {
                    sessionGet()
                }

                "sessionSave" -> {
                    sessionSave(payload)
                }

                "selectionPage" -> {
                    selectionPage(payload)
                }

                "bookHide" -> {
                    transaction { bookHide(payload) }
                }

                "searchKnowledge" -> {
                    searchKnowledge(payload)
                }

                "aiArtifactList" -> {
                    aiArtifactList(payload)
                }

                "aiArtifactSave" -> {
                    transaction { aiArtifactSave(payload) }
                }

                "aiArtifactDelete" -> {
                    transaction { aiArtifactDelete(payload) }
                }

                "aiQueueEnqueue" -> {
                    transaction { aiQueueEnqueue(payload) }
                }

                "aiQueueList" -> {
                    aiQueueList(payload)
                }

                "aiQueueUpdate" -> {
                    transaction { aiQueueUpdate(payload) }
                }

                "aiQueueDelete" -> {
                    transaction { aiQueueDelete(payload) }
                }

                "srsCardListDue" -> {
                    transaction { srsCardListDue(payload) }
                }

                "srsCardUpsert" -> {
                    transaction { srsCardUpsert(payload) }
                }

                "srsCardReview" -> {
                    transaction { srsCardReview(payload) }
                }

                "srsCardDelete" -> {
                    transaction { srsCardDelete(payload) }
                }

                "statisticsSummary" -> {
                    statisticsSummary(payload)
                }

                "book" -> {
                    JSONObject().put("book", book(id(payload)))
                }

                "booksByIds" -> {
                    val arr = if (payload.has("ids") && !payload.isNull("ids")) payload.getJSONArray("ids") else JSONArray()
                    val reqIds = (0 until arr.length()).mapNotNull { idx -> (arr.get(idx) as? String)?.takeIf { it.isNotBlank() } }
                    val map = booksByIds(reqIds)
                    val outObj = JSONObject()
                    for ((k, v) in map) outObj.put(k, v)
                    JSONObject().put("books", outObj)
                }

                "annotations" -> {
                    annotations(payload)
                }

                "annotation" -> {
                    JSONObject().put("annotation", annotation(id(payload)))
                }

                "bookPatch" -> {
                    transaction { patchBook(payload) }
                }

                "annotationPatch" -> {
                    transaction { patchAnnotation(payload) }
                }

                "bookRemove" -> {
                    transaction { removeBook(payload) }
                }

                "annotationRemove" -> {
                    transaction { removeAnnotation(payload) }
                }

                "statistics" -> {
                    transaction { statistics() }
                }

                "booklists" -> {
                    JSONObject().put(
                        "items",
                        JSONArray(
                            rows("SELECT * FROM booklists ORDER BY created_at DESC,id").map {
                                JSONObject()
                                    .put("id", it["id"])
                                    .put("name", it["name"])
                                    .put("createdAt", number(it["created_at"]))
                                    .put("updatedAt", number(it["updated_at"]))
                            },
                        ),
                    )
                }

                else -> {
                    fail("unsupported_action")
                }
            }
        } catch (error: JSONException) {
            throw NativeStateFailure("invalid_payload")
        } catch (error: SQLiteException) {
            throw NativeStateFailure("database_error")
        }
    }

    private fun requireReady() {
        if (rows("SELECT state FROM native_core_migration WHERE id=1").singleOrNull()?.get("state") !=
            "complete"
        ) {
            fail("native_state_not_ready")
        }
    }

    private fun rows(
        sql: String,
        args: List<String> = emptyList(),
    ): List<Map<String, String?>> =
        database.rawQuery(sql, args.toTypedArray()).use { cursor ->
            val result = ArrayList<Map<String, String?>>()
            val cols = cursor.columnNames
            while (cursor.moveToNext()) result.add(row(cursor, cols))
            result
        }

    private fun row(
        cursor: Cursor,
        cols: Array<String> = cursor.columnNames,
    ): Map<String, String?> {
        val map = HashMap<String, String?>(cols.size * 2)
        for (i in cols.indices) {
            map[cols[i]] = if (cursor.isNull(i)) null else cursor.getString(i)
        }
        return map
    }

    private fun execute(
        sql: String,
        args: List<Any?> = emptyList(),
    ) = database.execSQL(sql, args.toTypedArray())

    private fun <T> transaction(body: () -> T): T {
        database.beginTransactionNonExclusive()
        try {
            val result = body()
            database.setTransactionSuccessful()
            return result
        } finally {
            try {
                database.endTransaction()
            } catch (error: SQLiteException) {
                // A lost COMMIT acknowledgement is not permission to repeat a destructive mutation.
                fail("commit_outcome_unknown")
            }
        }
    }

    private fun book(id: String) = bookDto(rows("SELECT * FROM books WHERE id=?", listOf(id)).singleOrNull() ?: fail("book_not_found"))

    fun booksByIds(ids: Collection<String>): Map<String, JSONObject> {
        requireReady()
        val unique = ids.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        if (unique.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, JSONObject>()
        for (chunk in unique.chunked(450)) {
            val placeholders = chunk.joinToString(",") { "?" }
            for (row in rows("SELECT * FROM books WHERE id IN ($placeholders)", chunk)) {
                val dto = bookDto(row)
                val id = dto.optString("id")
                if (id.isNotEmpty()) out[id] = dto
            }
        }
        return out
    }

    private fun bookDto(row: Map<String, String?>): JSONObject {
        val result = JSONObject()
        for ((key, column) in BOOK_COLUMNS) {
            val raw = row[column]
            result.put(
                key,
                when {
                    raw == null -> JSONObject.NULL
                    key in JSON_FIELDS -> parseStored(raw, key == "tags")
                    key in NUMBERS -> number(raw)
                    else -> raw
                },
            )
        }
        result.put("hasCover", row["has_cover"] == "1")
        // IDs need not be UUIDs in legacy libraries. Never turn an identifier into a path escape.
        val id = row["id"] ?: fail("library_schema_mismatch")
        val safeId = id.isNotEmpty() && id != "." && id != ".." && !id.contains('/') && !id.contains('\\') && !id.contains('\u0000')
        result.put("coverPath", if (row["has_cover"] == "1" && safeId) File(directory, "covers/$id.jpg").path else JSONObject.NULL)
        return result
    }

    private fun parseStored(
        raw: String,
        array: Boolean,
    ): Any =
        try {
            if (array) JSONArray(raw) else JSONObject(raw)
        } catch (error: JSONException) {
            fail("library_schema_mismatch")
        }

    private fun annotationDto(row: Map<String, String?>): JSONObject {
        val result = JSONObject()
        for ((key, column) in ANNOTATION_COLUMNS) {
            result.put(
                key,
                if (key ==
                    "createdAt"
                ) {
                    number(row[column])
                } else {
                    row[column] ?: JSONObject.NULL
                },
            )
        }
        return result
            .put("bookTitle", row["book_title"] ?: JSONObject.NULL)
            .put("bookAuthor", row["book_author"] ?: JSONObject.NULL)
            .put("sourceMissing", row["book_title"] == null)
    }

    private fun annotation(id: String) =
        annotationDto(rows(ANNOTATION_SELECT + " WHERE a.id=?", listOf(id)).singleOrNull() ?: fail("annotation_not_found"))

    private fun page(
        payload: JSONObject,
        sql: String,
        args: List<String>,
        transform: (Map<String, String?>) -> JSONObject,
        comparator: Comparator<JSONObject>? = null,
        acceptRow: ((Map<String, String?>) -> Boolean)? = null,
        accept: (JSONObject) -> Boolean,
    ): JSONObject {
        val offset = integer(payload, "offset", 0, Int.MAX_VALUE)
        val limit = integer(payload, "limit", 50, 256)
        if (limit == 0) fail("invalid_payload")
        val items = JSONArray()
        val candidates = if (comparator == null) null else ArrayList<JSONObject>()
        var total = 0L
        database.rawQuery(sql, args.toTypedArray()).use { cursor ->
            val cols = cursor.columnNames
            while (cursor.moveToNext()) {
                val r = row(cursor, cols)
                if (acceptRow != null) {
                    if (!acceptRow(r)) continue
                    if (candidates != null) {
                        candidates.add(transform(r))
                    } else if (total >= offset && items.length() < limit) {
                        items.put(transform(r))
                    }
                    total++
                } else {
                    val dto = transform(r)
                    if (!accept(dto)) continue
                    if (candidates != null) {
                        candidates.add(dto)
                    } else if (total >= offset && items.length() < limit) {
                        items.put(dto)
                    }
                    total++
                }
            }
        }
        if (candidates != null && comparator != null) {
            candidates.sortWith(comparator)
            candidates
                .asSequence()
                .drop(offset)
                .take(limit)
                .forEach { items.put(it) }
        }
        return JSONObject().put("items", items).put("total", total)
    }

    private fun books(payload: JSONObject): JSONObject {
        filters(payload, setOf("query", "readingOnly", "offset", "limit", "sort", "kind", "readingStatus"))
        val query = if (payload.has("query")) normalize(text(payload, "query", 4096)) else ""
        val words = query.split(' ').filter { it.isNotEmpty() }
        val reading = if (payload.has("readingOnly")) payload.get("readingOnly") as? Boolean ?: fail("invalid_payload") else false
        val kind =
            if (payload.has("kind")) {
                text(payload, "kind", 32).also {
                    if (it !in
                        setOf("book", "paper")
                    ) {
                        fail("unsupported_filter")
                    }
                }
            } else {
                null
            }
        val status =
            if (payload.has("readingStatus")) {
                text(payload, "readingStatus", 32)
                    .let { if (it == "unread") "unmarked" else it }
                    .also { if (it !in STATUSES) fail("unsupported_filter") }
            } else {
                null
            }
        val sort =
            if (payload.has("sort")) {
                text(payload, "sort", 32).also {
                    if (it !in
                        setOf("recent", "title", "author", "added", "pinned")
                    ) {
                        fail("unsupported_filter")
                    }
                }
            } else {
                null
            }
        val pins = "CASE WHEN pinned_at>0 THEN pinned_at ELSE 0 END DESC,"
        val recent = "CASE WHEN last_read_at>0 THEN last_read_at ELSE 0 END DESC,"
        val order =
            when (sort) {
                "title", "author" -> "id"
                "added" -> pins + "added_at DESC,id"
                "recent", "pinned" -> pins + recent + "id"
                else -> if (reading) "coalesce(last_read_at,added_at) DESC,added_at DESC,id" else pins + recent + "added_at DESC,id"
            }
        val whereParts = ArrayList<String>(2)
        val args = ArrayList<String>(2)
        if (kind == "paper") whereParts.add("kind='paper'")
        else if (kind == "book") whereParts.add("(kind IS NULL OR kind!='paper')")
        val hasHiddenCol = runCatching { rows("PRAGMA table_info(books)").any { it["name"] == "hidden_at" } }.getOrDefault(false)
        if (hasHiddenCol) whereParts.add("hidden_at IS NULL")
        val ftsMatchedIds = if (query.isNotEmpty()) ftsBookRowIds(query, booksFtsMode) else null
        val whereClause = if (whereParts.isEmpty()) "" else " WHERE " + whereParts.joinToString(" AND ")
        val acceptRow: (Map<String, String?>) -> Boolean = { row ->
            val explicit = row["reading_status"]?.let { if (it == "unread") "unmarked" else it }
            val effective =
                if (explicit != null && explicit in STATUSES) {
                    explicit
                } else if ((number(row["last_read_at"])?.toDouble() ?: 0.0) > 0) {
                    "reading"
                } else {
                    "unmarked"
                }
            val rowKind = if (row["kind"] == "paper") "paper" else "book"
            val matchStatusAndKind = (!reading || effective == "reading") && (status == null || effective == status) && (kind == null || rowKind == kind)
            if (!matchStatusAndKind) {
                false
            } else if (words.isEmpty()) {
                true
            } else if (ftsMatchedIds != null) {
                (row["id"] ?: "") in ftsMatchedIds
            } else {
                val rawTags = row["tags"] ?: fail("library_schema_mismatch")
                val tags = parseStored(rawTags, true) as JSONArray
                val tokens =
                    ArrayList<String>(2 + tags.length()).apply {
                        add(normalize(row["title"] ?: ""))
                        add(normalize(row["author"] ?: ""))
                        for (i in 0 until tags.length()) {
                            add(normalize(tags.get(i) as? String ?: fail("library_schema_mismatch")))
                        }
                    }
                words.all { word -> tokens.any { it.contains(word) } }
            }
        }
        if (sort == "title" || sort == "author") {
            val offset = integer(payload, "offset", 0, Int.MAX_VALUE)
            val limit = integer(payload, "limit", 50, 256)
            if (limit == 0) fail("invalid_payload")
            val collator = Collator.getInstance(Locale.CHINESE)
            data class SortEntry(val row: Map<String, String?>, val pinned: Double, val normKey: String, val id: String)
            val entries = ArrayList<SortEntry>()
            database.rawQuery("SELECT $SLIM_BOOK_COLUMNS FROM books$whereClause ORDER BY $order", args.toTypedArray()).use { cursor ->
                val cols = cursor.columnNames
                while (cursor.moveToNext()) {
                    val r = row(cursor, cols)
                    if (!acceptRow(r)) continue
                    val pinned = number(r["pinned_at"])?.toDouble() ?: 0.0
                    val normKey = normalize(r[sort] ?: "")
                    val id = r["id"] ?: fail("library_schema_mismatch")
                    entries.add(SortEntry(r, pinned, normKey, id))
                }
            }
            entries.sortWith { a, b ->
                val pinOrder = b.pinned.compareTo(a.pinned)
                if (pinOrder != 0) {
                    pinOrder
                } else {
                    val textOrder = collator.compare(a.normKey, b.normKey)
                    if (textOrder != 0) textOrder else a.id.compareTo(b.id)
                }
            }
            val items = JSONArray()
            entries
                .asSequence()
                .drop(offset)
                .take(limit)
                .forEach { items.put(bookDto(it.row)) }
            return JSONObject().put("items", items).put("total", entries.size.toLong())
        }
        return page(payload, "SELECT $SLIM_BOOK_COLUMNS FROM books$whereClause ORDER BY $order", args, ::bookDto, null, acceptRow) { true }
    }

    private fun effectiveStatus(dto: JSONObject): String {
        val explicit = dto.optString("readingStatus").let { if (it == "unread") "unmarked" else it }
        if (explicit in STATUSES) return explicit
        return if (((dto.get("lastReadAt") as? Number)?.toDouble() ?: 0.0) > 0) "reading" else "unmarked"
    }

    private fun filters(
        payload: JSONObject,
        allowed: Set<String>,
    ) {
        if (payload.keys().asSequence().any { it !in allowed }) fail("unsupported_filter")
    }

    private fun annotations(payload: JSONObject): JSONObject {
        filters(payload, setOf("query", "bookId", "offset", "limit", "filter", "color", "sort"))
        val filter = if (payload.has("filter")) text(payload, "filter", 32) else "all"
        if (filter !in setOf("all", "thoughts", "highlights", "bookmarks")) fail("unsupported_filter")
        val color = if (payload.has("color")) text(payload, "color", 32).lowercase(Locale.ROOT) else ""
        if (color !in setOf("", "all", "yellow", "green", "blue", "red", "pink")) fail("unsupported_filter")
        val sort = if (payload.has("sort")) text(payload, "sort", 32).lowercase(Locale.ROOT) else "newest"
        if (sort !in setOf("newest", "oldest")) fail("unsupported_filter")
        val query = if (payload.has("query")) text(payload, "query", 4096).trim().lowercase(Locale.ROOT) else ""
        val whereParts = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (payload.has("bookId")) {
            whereParts.add("a.book_id=?")
            args.add(text(payload, "bookId", 4096))
        }
        when (filter) {
            "thoughts" -> whereParts.add("a.note IS NOT NULL AND length(trim(a.note)) > 0")
            "highlights" -> whereParts.add("coalesce(a.kind,'highlight')='highlight'")
            "bookmarks" -> whereParts.add("a.kind='bookmark'")
        }
        if (color.isNotEmpty() && color != "all") {
            whereParts.add("coalesce(a.kind,'highlight')<>'bookmark'")
            if (color == "red") {
                whereParts.add("lower(coalesce(a.color,'yellow')) IN ('red','pink')")
            } else {
                whereParts.add("lower(coalesce(a.color,'yellow'))=?")
                args.add(color)
            }
        }
        val whereSql = if (whereParts.isEmpty()) "" else " WHERE " + whereParts.joinToString(" AND ")
        val orderClause = if (sort == "oldest") " ORDER BY a.created_at ASC,a.id" else " ORDER BY a.created_at DESC,a.id"
        val ftsMatchedIds = if (query.isNotEmpty()) ftsAnnotationRowIds(query, annotationsFtsMode) else null
        return page(
            payload,
            ANNOTATION_SELECT + whereSql + orderClause,
            args,
            ::annotationDto,
            null,
            { row ->
                query.isEmpty() ||
                    (ftsMatchedIds != null && (row["id"] ?: "") in ftsMatchedIds) ||
                    listOf("text", "note", "book_title", "book_author").any {
                        (row[it] ?: "").lowercase(Locale.ROOT).contains(query)
                    }
            },
        ) { true }
    }

    private fun patchBook(payload: JSONObject): JSONObject {
        val id = id(payload)
        val current = book(id)
        val before = payload.getJSONObject("before")
        identity(before, current, listOf("id"))
        val patch = payload.getJSONObject("patch")
        val changes = linkedMapOf<String, Any?>()
        for (key in patch.keys()) {
            if (key !in EDITABLE_BOOK) fail("unsupported_field")
            if (!before.has(key)) fail("invalid_payload")
            val next = patch.get(key)
            if (equal(next, before.get(key))) continue
            if (!equal(current.get(key), before.get(key))) fail("book_conflict")
            validateBookField(key, next)
            changes[key] = if (next == JSONObject.NULL) null else next
        }
        if (changes.containsKey("tags") &&
            (!current.isNull("classification") || changes.containsKey("classification"))
        ) {
            fail("classification_required")
        }
        if (changes.containsKey("classification")) {
            identity(before, current, listOf("classification", "tags", "title", "author", "publisher", "publicationDate", "description"))
            val next = changes["classification"] as? JSONObject ?: fail("invalid_classification")
            validateClassification(next)
            val old = if (current.isNull("classification")) null else current.getJSONObject("classification")
            val revision = if (old == null) 0.0 else (old.get("revision") as? Number)?.toDouble() ?: fail("invalid_classification")
            if ((next.get("revision") as Number).toDouble() != revision + 1) fail("classification_conflict")
            requireManualEdits(old, next)
            changes["tags"] = classificationTags(next)
        }
        if (changes.isNotEmpty()) update("books", id, changes, BOOK_COLUMNS)
        return JSONObject().put("book", book(id))
    }

    private fun validateBookField(
        key: String,
        value: Any?,
    ) {
        if (key == "classification") {
            if (value !is JSONObject) fail("invalid_classification")
            return
        }
        if (key == "tags") {
            legacyTags(value)
            return
        }
        if (value == JSONObject.NULL || value == null) {
            if (key in setOf("title", "author", "kind")) fail("invalid_payload")
            return
        }
        when (key) {
            "pinnedAt" -> {
                if (value !is Number || !value.toDouble().isFinite() || value.toDouble() < 0 ||
                    value.toDouble() > 9007199254740991.0 ||
                    value.toDouble() % 1 != 0.0
                ) {
                    fail("invalid_payload")
                }
            }

            "readingStatus" -> {
                if (value !is String || value !in STATUSES) fail("invalid_payload")
            }

            "kind" -> {
                if (value != "book" && value != "paper") fail("invalid_payload")
            }

            else -> {
                if (value !is String || value.length > 65536 || value.contains('\u0000') ||
                    (key == "title" && value.trim().isEmpty())
                ) {
                    fail("invalid_payload")
                }
            }
        }
    }

    private fun patchAnnotation(payload: JSONObject): JSONObject {
        val id = id(payload)
        val current = annotation(id)
        val before = payload.getJSONObject("before")
        identity(before, current, listOf("id", "bookId", "cfi", "text", "kind", "createdAt"))
        val patch = payload.getJSONObject("patch")
        val changes = linkedMapOf<String, Any?>()
        for (key in patch.keys()) {
            if (key != "note" && key != "color") fail("unsupported_field")
            if (!before.has(key)) fail("invalid_payload")
            val next = patch.get(key)
            if (equal(next, before.get(key))) continue
            if (!equal(current.get(key), before.get(key))) fail("annotation_conflict")
            if (key == "note" && (next == null || next == JSONObject.NULL)) {
                changes[key] = null
            } else {
                if (next !is String || next.length > 1048576 || next.contains('\u0000')) fail("invalid_payload")
                if (key == "color" && next !in COLORS) fail("invalid_payload")
                changes[key] = next
            }
        }
        if (changes.isNotEmpty()) update("annotations", id, changes, ANNOTATION_COLUMNS)
        return JSONObject().put("annotation", annotation(id))
    }

    private fun update(
        table: String,
        id: String,
        changes: Map<String, Any?>,
        columns: Map<String, String>,
    ) {
        execute(
            "UPDATE $table SET " + changes.keys.joinToString(",") { "${columns.getValue(it)}=?" } + " WHERE id=?",
            changes.values.map { if (it is JSONObject || it is JSONArray) it.toString() else it } + id,
        )
        if (rows("SELECT changes() AS n").single()["n"] != "1") fail("write_conflict")
    }

    private fun removeBook(payload: JSONObject): JSONObject {
        val id = id(payload)
        val current = book(id)
        identity(payload.getJSONObject("before"), current, BOOK_COLUMNS.keys.toList() + "hasCover")
        if (!current.isNull("sourceRef")) fail("source_linked_book")
        execute("DELETE FROM annotations WHERE book_id=?", listOf(id))
        execute("DELETE FROM booklist_items WHERE book_id=?", listOf(id))
        execute("DELETE FROM books WHERE id=?", listOf(id))
        return JSONObject().put("removed", true).put("filesRetained", true)
    }

    private fun removeAnnotation(payload: JSONObject): JSONObject {
        val id = id(payload)
        identity(payload.getJSONObject("before"), annotation(id), ANNOTATION_COLUMNS.keys.toList())
        execute("DELETE FROM annotations WHERE id=?", listOf(id))
        return JSONObject().put("removed", true)
    }

    /** Mirrors readingLog.loadDaily: h: rows are landed DIFFERENCES, not duplicate full counters. */
    private fun statistics(): JSONObject {
        val live = rows("SELECT id,title,kind,added_at FROM books ORDER BY added_at,id")
        val byId = live.associateBy { it["id"]!! }
        val hashes = rows("SELECT book_id,hash FROM native_core_hashes").associate { it["book_id"]!! to it["hash"]!! }
        val byHash = linkedMapOf<String, Map<String, String?>>()
        for (b in live) hashes[b["id"]]?.let { byHash.putIfAbsent(it, b) }
        val daily = sortedMapOf<String, LinkedHashMap<String, JSONObject>>()
        for (stored in rows("SELECT key,seconds,json FROM native_core_reading ORDER BY key")) {
            val r =
                try {
                    JSONObject(stored["json"] ?: fail("library_schema_mismatch"))
                } catch (
                    e: JSONException,
                ) {
                    fail("library_schema_mismatch")
                }
            val key = stored["key"] ?: fail("library_schema_mismatch")
            val parts = key.split('|', limit = 3)
            val seconds = number(stored["seconds"]) ?: fail("library_schema_mismatch")
            if (parts.size != 3 || parts[0].isEmpty() || !Regex("\\d{4}-\\d{2}-\\d{2}").matches(parts[1]) || seconds.toDouble() <= 0 ||
                r.optString("key") != key ||
                !equal(r.get("seconds"), seconds)
            ) {
                fail("library_schema_mismatch")
            }
            val ref = parts[2]
            val bookId = if (ref.startsWith("id:") && ref.length > 3) ref.substring(3) else null
            val hash =
                if (bookId !=
                    null
                ) {
                    hashes[bookId]
                } else if (ref.startsWith("h:") && ref.length > 2) {
                    ref.substring(2)
                } else {
                    fail("library_schema_mismatch")
                }
            val canonical = hash?.let { byHash[it] }
            val book = canonical ?: bookId?.let { byId[it] }
            val aggregationKey =
                if (book != null) {
                    "id:${book["id"]}"
                } else if (hash != null) {
                    "h:$hash"
                } else {
                    "t:${r.optString("title")}"
                }
            val day = daily.getOrPut(parts[1]) { linkedMapOf() }
            val previous = day[aggregationKey]
            val title = book?.get("title")?.takeIf { it.isNotEmpty() } ?: r.optString("title")
            val kind = if ((if (book != null) book["kind"] else r.optString("kind")) == "paper") "paper" else "book"
            val item =
                previous ?: JSONObject()
                    .put("key", aggregationKey)
                    .put("title", title)
                    .put("kind", kind)
                    .put("seconds", 0)
            if (book != null) item.put("bookId", book["id"])
            if (previous != null && item.optString("title").isEmpty() &&
                r.optString("title").isNotEmpty()
            ) {
                item.put("title", r.optString("title"))
            }
            item.put("seconds", (item.get("seconds") as Number).toDouble() + seconds.toDouble())
            day[aggregationKey] = item
        }
        val collator = Collator.getInstance()
        val order =
            compareByDescending<JSONObject> { (it.get("seconds") as Number).toDouble() }
                .thenComparator { a, b -> collator.compare(a.getString("title"), b.getString("title")) }
                .thenComparator { a, b -> collator.compare(a.getString("key"), b.getString("key")) }
        val dailyDto = JSONObject()
        val totals = linkedMapOf<String, JSONObject>()
        var total = 0.0
        var activeDays = 0
        for ((day, items) in daily) {
            val sorted = items.values.sortedWith(order)
            val seconds = sorted.sumOf { (it.get("seconds") as Number).toDouble() }
            if (seconds >= 60) activeDays++
            total += seconds
            dailyDto.put(day, JSONObject().put("seconds", seconds).put("books", JSONArray(sorted)))
            for (item in sorted) {
                val key = item.getString("key")
                val aggregate = totals[key] ?: JSONObject(item.toString()).put("seconds", 0)
                aggregate.put("seconds", (aggregate.get("seconds") as Number).toDouble() + (item.get("seconds") as Number).toDouble())
                if (aggregate.optString("title").isEmpty()) aggregate.put("title", item.getString("title"))
                if (aggregate.isNull("bookId") && !item.isNull("bookId")) aggregate.put("bookId", item.get("bookId"))
                totals[key] = aggregate
            }
        }
        return JSONObject()
            .put("daily", dailyDto)
            .put(
                "books",
                JSONArray(totals.values.sortedWith(order)),
            ).put("totalSeconds", total)
            .put("activeDays", activeDays)
            .put("activeDaySeconds", 60)
    }

    private fun bookInfo(bookId: String): JSONObject {
        val dto = book(bookId)
        val fmt = jStr(dto, "format").lowercase(Locale.ROOT)
        return JSONObject()
            .put("ok", true)
            .put("effectiveReadingStatus", effectiveStatus(dto))
            .put("supported", fmt in SUPPORTED_FORMATS)
    }

    private fun defaultLibrarySession(): JSONObject =
        JSONObject()
            .put("keyword", "")
            .put("formatFilter", "")
            .put("languageFilter", "")
            .put("categoryFilter", "")
            .put("audienceFilter", "")
            .put("workCountryFilter", "")
            .put("workPeriodFilter", "")
            .put("statusFilter", "")
            .put("availabilityFilter", "")
            .put("classificationStatusFilter", "")
            .put("textbookFilter", "")
            .put("ancientTextFilter", "")
            .put("activeBooklistId", "")
            .put("lastViewedBookId", "")
            .put("tagFilter", JSONArray())
            .put("tagMode", "and")
            .put("orderedBookIds", JSONArray())
            .put("returnedFromReader", false)
            .put("sortBy", "recent")
            .put("page", 1)
            .put("pageSize", 12)

    private fun sessionGet(): JSONObject {
        val savedRaw =
            runCatching {
                rows("SELECT json FROM native_core_kv WHERE key='library_session'").singleOrNull()?.get("json")
            }.getOrNull()
        val session = defaultLibrarySession()
        if (!savedRaw.isNullOrBlank()) {
            runCatching {
                val parsed = JSONObject(savedRaw)
                for (k in parsed.keys()) {
                    session.put(k, parsed.get(k))
                }
            }
        }
        val categories = JSONArray()
        for ((id, label) in CATEGORIES) {
            categories.put(JSONObject().put("id", id).put("label", label))
        }
        return JSONObject()
            .put("ok", true)
            .put("session", session)
            .put("defaults", defaultLibrarySession())
            .put("categories", categories)
    }

    private fun sessionSave(payload: JSONObject): JSONObject {
        val patch = jObj(payload, "session") ?: JSONObject()
        val current = sessionGet().getJSONObject("session")
        for (k in patch.keys()) {
            current.put(k, patch.get(k))
        }
        if (payload.has("selectionToken") && !payload.isNull("selectionToken")) {
            val token = payload.getString("selectionToken")
            val entry = selectionTokens[token]
            if (entry != null && entry.second >= System.currentTimeMillis()) {
                current.put("orderedBookIds", JSONArray(entry.first.take(10_000)))
            }
        }
        ensureAdditiveSchema()
        execute(
            "INSERT OR REPLACE INTO native_core_kv(key, json) VALUES ('library_session', ?)",
            listOf(current.toString()),
        )
        return JSONObject()
            .put("ok", true)
            .put("session", current)
            .put("durability", "native-core-kv")
    }

    private fun selectionPage(payload: JSONObject): JSONObject {
        val token = jStr(payload, "token")
        val offset = integer(payload, "offset", 0, Int.MAX_VALUE)
        val limit = integer(payload, "limit", 50, 500)
        val entry = selectionTokens[token]
        if (entry == null || entry.second < System.currentTimeMillis()) fail("stale_library_selection")
        val slice = entry.first.drop(offset).take(limit)
        return JSONObject()
            .put("ok", true)
            .put("ids", JSONArray().apply { slice.forEach { put(it) } })
            .put("total", entry.first.size)
    }

    private fun bookHide(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val bookId = id(payload)
        val hide = jBool(payload, "hidden", true)
        execute(
            "UPDATE books SET hidden_at=? WHERE id=?",
            listOf(if (hide) System.currentTimeMillis() else null, bookId),
        )
        if (rows("SELECT changes() AS n").single()["n"] != "1") fail("book_not_found")
        return JSONObject().put("ok", true).put("id", bookId).put("hidden", hide)
    }

    private fun libraryPage(payload: JSONObject): JSONObject {
        val mode = jStr(payload, "mode", "library")
        if (mode != "library" && mode != "reading") fail("invalid_payload")
        val reading = mode == "reading"
        val tab = jStr(payload, "tab", "reading")
        val includeHidden = jBool(payload, "includeHidden", false)
        val baseSession = if (reading) defaultLibrarySession() else sessionGet().getJSONObject("session")
        val patch = jObj(payload, "session")
        if (patch != null) {
            for (k in patch.keys()) baseSession.put(k, patch.get(k))
        }
        val keyword = normalize(jStr(baseSession, "keyword", ""))
        val words = keyword.split(' ').filter { it.isNotEmpty() }
        val categoryFilter = jStr(baseSession, "categoryFilter", "")
        val statusFilter = jStr(baseSession, "statusFilter", "")
        val formatFilter = jStr(baseSession, "formatFilter", "").lowercase(Locale.ROOT)
        val languageFilter = jStr(baseSession, "languageFilter", "")
        val audienceFilter = jStr(baseSession, "audienceFilter", "")
        val countryFilter = jStr(baseSession, "workCountryFilter", "")
        val periodFilter = jStr(baseSession, "workPeriodFilter", "")
        val availabilityFilter = jStr(baseSession, "availabilityFilter", "")
        val classStatusFilter = jStr(baseSession, "classificationStatusFilter", "")
        val textbookFilter = jStr(baseSession, "textbookFilter", "")
        val ancientFilter = jStr(baseSession, "ancientTextFilter", "")
        val activeBooklistId = jStr(baseSession, "activeBooklistId", "")
        val tagMode = jStr(baseSession, "tagMode", "and")
        val tagFilterArr = jArr(baseSession, "tagFilter")
        val tagFilters =
            if (tagFilterArr != null) {
                (0 until tagFilterArr.length()).mapNotNull { jArrStr(tagFilterArr, it).takeIf(String::isNotBlank) }.map(::normalize)
            } else {
                emptyList()
            }
        val sortBy = jStr(baseSession, "sortBy", "recent")
        val pageSize = jInt(baseSession, "pageSize", 12).coerceIn(1, 500)
        val reqPage = jInt(baseSession, "page", 1).coerceAtLeast(1)
        val restore = jBool(payload, "restore", false)
        val lastViewedId = jStr(baseSession, "lastViewedBookId", "")

        val booklistMembers: Set<String>? =
            if (!reading && activeBooklistId.isNotEmpty()) {
                rows("SELECT book_id FROM booklist_items WHERE booklist_id=?", listOf(activeBooklistId))
                    .mapNotNull { it["book_id"] }
                    .toSet()
            } else {
                null
            }

        val hasHiddenCol = runCatching { rows("PRAGMA table_info(books)").any { it["name"] == "hidden_at" } }.getOrDefault(false)
        val whereClause = if (!includeHidden && hasHiddenCol) " WHERE hidden_at IS NULL" else ""
        val ftsMatchedIds = if (keyword.isNotEmpty()) ftsBookRowIds(keyword, booksFtsMode) else null
        val categoryLabelsSet = CATEGORIES.values.toSet()

        val catCounts = LinkedHashMap<String, Int>()
        val tagCounts = LinkedHashMap<String, Int>()
        val formatCounts = LinkedHashMap<String, Int>()
        val langCounts = LinkedHashMap<String, Int>()
        val audienceCounts = LinkedHashMap<String, Int>()
        val countryCounts = LinkedHashMap<String, Int>()
        val periodCounts = LinkedHashMap<String, Int>()
        val tabCounts = linkedMapOf("reading" to 0, "recent" to 0, "wanted" to 0, "paused" to 0, "finished" to 0, "abandoned" to 0)
        var totalReadingSeconds = 0.0
        var lastReadCandidate: Map<String, String?>? = null
        var lastReadTs = 0.0
        var allCount = 0

        val filtered = ArrayList<Map<String, String?>>()
        val effectiveMap = HashMap<String, String>()

        fun bump(map: MutableMap<String, Int>, key: String) {
            if (key.isNotEmpty()) map[key] = (map[key] ?: 0) + 1
        }

        database.rawQuery("SELECT $SLIM_BOOK_COLUMNS FROM books$whereClause", emptyArray()).use { cursor ->
            val cols = cursor.columnNames
            while (cursor.moveToNext()) {
                val r = row(cursor, cols)
                allCount++
                val idVal = r["id"] ?: continue
                val explicit = r["reading_status"]?.let { if (it == "unread") "unmarked" else it }
                val lrAt = number(r["last_read_at"])?.toDouble() ?: 0.0
                val eff =
                    if (explicit != null && explicit in STATUSES) {
                        explicit
                    } else if (lrAt > 0.0) {
                        "reading"
                    } else {
                        "unmarked"
                    }
                effectiveMap[idVal] = eff
                if (eff != "unmarked" && eff in tabCounts) tabCounts[eff] = (tabCounts[eff] ?: 0) + 1
                val fmt = (r["format"] ?: "").lowercase(Locale.ROOT)
                if (lrAt > 0.0) {
                    tabCounts["recent"] = (tabCounts["recent"] ?: 0) + 1
                    if (fmt in SUPPORTED_FORMATS && lrAt > lastReadTs) {
                        lastReadTs = lrAt
                        lastReadCandidate = r
                    }
                }
                totalReadingSeconds += number(r["reading_seconds"])?.toDouble() ?: 0.0

                val clsObj = r["classification"]?.takeIf { it.isNotBlank() && it != "null" }?.let { runCatching { JSONObject(it) }.getOrNull() }
                val catVal = clsObj?.let { jObj(it, "category") }?.let { jStr(it, "value") }?.takeIf { it.isNotBlank() } ?: "__unclassified__"
                bump(catCounts, catVal)
                val tagsArr = runCatching { JSONArray(r["tags"] ?: "[]") }.getOrNull() ?: JSONArray()
                val seenTags = HashSet<String>()
                for (i in 0 until tagsArr.length()) {
                    val t = jArrStr(tagsArr, i)
                    if (t.isNotBlank() && t !in categoryLabelsSet && seenTags.add(t)) bump(tagCounts, t)
                }
                bump(formatCounts, fmt)
                val lang = r["language"]?.trim().orEmpty()
                if (lang.isNotEmpty()) bump(langCounts, lang)
                val facetsObj = clsObj?.let { jObj(it, "facets") }
                val aud = facetsObj?.let { jStr(it, "audience") }.orEmpty()
                val country = facetsObj?.let { jStr(it, "workCountry") }.orEmpty()
                val period = facetsObj?.let { jStr(it, "workPeriod") }.orEmpty()
                if (aud.isNotEmpty()) bump(audienceCounts, aud)
                if (country.isNotEmpty()) bump(countryCounts, country)
                if (period.isNotEmpty()) bump(periodCounts, period)

                // Filtering
                if (reading) {
                    if (tab == "recent") {
                        if (lrAt <= 0.0) continue
                    } else if (eff != tab) {
                        continue
                    }
                } else if (booklistMembers != null && idVal !in booklistMembers) {
                    continue
                }
                if (statusFilter.isNotEmpty() && eff != statusFilter) continue
                if (formatFilter.isNotEmpty() && fmt != formatFilter) continue
                if (languageFilter.isNotEmpty() && normalize(lang) != normalize(languageFilter)) continue
                if (categoryFilter.isNotEmpty() && catVal != categoryFilter) continue
                if (audienceFilter.isNotEmpty() && normalize(aud) != normalize(audienceFilter)) continue
                if (countryFilter.isNotEmpty() && normalize(country) != normalize(countryFilter)) continue
                if (periodFilter.isNotEmpty() && normalize(period) != normalize(periodFilter)) continue
                if (availabilityFilter.isNotEmpty()) {
                    val avail = r["file_availability"] ?: "available"
                    val matchAvail =
                        when (availabilityFilter) {
                            "available" -> avail == "available" || avail.isBlank()
                            "unavailable" -> avail == "missing" || avail == "permission-denied"
                            else -> avail == availabilityFilter
                        }
                    if (!matchAvail) continue
                }
                val isComplete = clsObj != null && catVal != "__unclassified__" && (jArr(clsObj, "topics")?.length() ?: 0) > 0
                if (classStatusFilter == "complete" && !isComplete) continue
                if (classStatusFilter == "incomplete" && (clsObj == null || isComplete)) continue
                if (classStatusFilter == "unclassified" && catVal != "__unclassified__") continue
                if (textbookFilter in setOf("true", "false", "unknown")) {
                    val has = facetsObj?.has("textbook") == true && !facetsObj.isNull("textbook")
                    val tv = if (has) jBool(facetsObj!!, "textbook").toString() else "unknown"
                    if (tv != textbookFilter) continue
                }
                if (ancientFilter in setOf("true", "false", "unknown")) {
                    val has = facetsObj?.has("ancientText") == true && !facetsObj.isNull("ancientText")
                    val av = if (has) jBool(facetsObj!!, "ancientText").toString() else "unknown"
                    if (av != ancientFilter) continue
                }
                if (tagFilters.isNotEmpty()) {
                    val normTags = (0 until tagsArr.length()).map { normalize(jArrStr(tagsArr, it)) }.toSet()
                    val okTags =
                        if (tagMode == "or") {
                            tagFilters.any { it in normTags }
                        } else {
                            tagFilters.all { it in normTags }
                        }
                    if (!okTags) continue
                }
                if (words.isNotEmpty()) {
                    val matchKw =
                        if (ftsMatchedIds != null) {
                            idVal in ftsMatchedIds
                        } else {
                            val titleN = normalize(r["title"] ?: "")
                            val authorN = normalize(r["author"] ?: "")
                            val pubN = normalize(r["publisher"] ?: "")
                            val tagNorms = (0 until tagsArr.length()).map { normalize(jArrStr(tagsArr, it)) }
                            words.all { w ->
                                titleN.contains(w) || authorN.contains(w) || pubN.contains(w) || tagNorms.any { it.contains(w) }
                            }
                        }
                    if (!matchKw) continue
                }
                filtered.add(r)
            }
        }

        val collator = Collator.getInstance(Locale.CHINESE)
        val orderedIdsArr = if (!reading) jArr(baseSession, "orderedBookIds") else null
        val orderedPos =
            if (orderedIdsArr != null && orderedIdsArr.length() > 0 && words.isEmpty()) {
                (0 until orderedIdsArr.length()).associate { jArrStr(orderedIdsArr, it) to it }
            } else {
                emptyMap()
            }

        filtered.sortWith { a, b ->
            if (reading && sortBy == "recent") {
                val ta = if (tab == "recent") number(a["last_read_at"])?.toDouble() ?: 0.0 else number(a["last_read_at"])?.toDouble() ?: number(a["added_at"])?.toDouble() ?: 0.0
                val tb = if (tab == "recent") number(b["last_read_at"])?.toDouble() ?: 0.0 else number(b["last_read_at"])?.toDouble() ?: number(b["added_at"])?.toDouble() ?: 0.0
                val c = tb.compareTo(ta)
                return@sortWith if (c != 0) c else (a["id"] ?: "").compareTo(b["id"] ?: "")
            }
            if (!reading) {
                val pa = number(a["pinned_at"])?.toDouble() ?: 0.0
                val pb = number(b["pinned_at"])?.toDouble() ?: 0.0
                if (pa != pb) return@sortWith pb.compareTo(pa)
            }
            if (orderedPos.isNotEmpty()) {
                val ia = orderedPos[a["id"]]
                val ib = orderedPos[b["id"]]
                if (ia != null && ib != null && ia != ib) return@sortWith ia.compareTo(ib)
            }
            val cmp =
                when (sortBy) {
                    "added" -> (number(b["added_at"])?.toDouble() ?: 0.0).compareTo(number(a["added_at"])?.toDouble() ?: 0.0)
                    "published" -> (b["publication_date"] ?: "").compareTo(a["publication_date"] ?: "")
                    "title" -> collator.compare(normalize(a["title"] ?: ""), normalize(b["title"] ?: ""))
                    "author" -> collator.compare(normalize(a["author"] ?: ""), normalize(b["author"] ?: ""))
                    "progress" -> (number(b["progress"])?.toDouble() ?: 0.0).compareTo(number(a["progress"])?.toDouble() ?: 0.0)
                    else -> (number(b["last_read_at"])?.toDouble() ?: 0.0).compareTo(number(a["last_read_at"])?.toDouble() ?: 0.0)
                }
            if (cmp != 0) cmp else (a["id"] ?: "").compareTo(b["id"] ?: "")
        }

        val total = filtered.size
        val totalPages = if (total == 0) 1 else (total + pageSize - 1) / pageSize
        var targetPage = reqPage.coerceIn(1, totalPages)
        if (restore && lastViewedId.isNotEmpty()) {
            val idx = filtered.indexOfFirst { it["id"] == lastViewedId }
            if (idx >= 0) targetPage = (idx / pageSize) + 1
        }
        val start = ((targetPage - 1) * pageSize).coerceAtLeast(0)
        val pageSlice = filtered.drop(start).take(pageSize)
        val itemsArr = JSONArray()
        for (r in pageSlice) {
            val dto = bookDto(r)
            val idVal = jStr(dto, "id")
            val fmt = jStr(dto, "format").lowercase(Locale.ROOT)
            val clsObj = if (dto.isNull("classification")) null else jObj(dto, "classification")
            val hasCat = clsObj?.let { jObj(it, "category") }?.let { jStr(it, "value") }?.isNotBlank() == true
            val hasTopics = (clsObj?.let { jArr(it, "topics") }?.length() ?: 0) > 0
            dto.put("effectiveReadingStatus", effectiveMap[idVal] ?: "unmarked")
            dto.put("supported", fmt in SUPPORTED_FORMATS)
            dto.put("classificationComplete", hasCat && hasTopics)
            if (dto.isNull("fileAvailability")) dto.put("fileAvailability", "unknown")
            itemsArr.put(dto)
        }

        val token = java.util.UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        selectionTokens.entries.removeIf { it.value.second < now }
        while (selectionTokens.size >= 8) {
            val oldest = selectionTokens.keys.firstOrNull() ?: break
            selectionTokens.remove(oldest)
        }
        selectionTokens[token] = filtered.mapNotNull { it["id"] } to (now + 5 * 60_000L)

        fun facetArray(
            counts: Map<String, Int>,
            labels: Map<String, String> = emptyMap(),
        ): JSONArray {
            val arr = JSONArray()
            counts.entries.sortedWith { a, b -> collator.compare(a.key, b.key) }.forEach { (k, v) ->
                val lbl = if (k == "__unclassified__") "未分类" else labels[k] ?: k
                arr.put(JSONObject().put("value", k).put("label", lbl).put("count", v))
            }
            return arr
        }

        val facetsOut =
            JSONObject()
                .put("categoryFilter", facetArray(catCounts, CATEGORIES))
                .put("tagFilter", facetArray(tagCounts))
                .put("formatFilter", facetArray(formatCounts, FORMAT_LABELS))
                .put("languageFilter", facetArray(langCounts))
                .put("audienceFilter", facetArray(audienceCounts))
                .put("workCountryFilter", facetArray(countryCounts))
                .put("workPeriodFilter", facetArray(periodCounts))

        val lastReadOut =
            lastReadCandidate?.let { lr ->
                JSONObject()
                    .put("id", lr["id"])
                    .put("title", lr["title"] ?: "")
                    .put("author", lr["author"] ?: "")
                    .put("format", lr["format"] ?: "")
                    .put("progress", number(lr["progress"]) ?: 0.0)
                    .put("lastReadAt", number(lr["last_read_at"]) ?: 0L)
                    .put("supported", true)
                    .put("fileAvailability", lr["file_availability"] ?: "unknown")
            } ?: JSONObject.NULL

        baseSession.put("page", targetPage).put("pageSize", pageSize)
        return JSONObject()
            .put("ok", true)
            .put("items", itemsArr)
            .put("total", total)
            .put("totalPages", totalPages)
            .put("page", targetPage)
            .put("pageSize", pageSize)
            .put("selectionToken", token)
            .put("facets", facetsOut)
            .put("session", baseSession)
            .put("tabCounts", JSONObject().apply { tabCounts.forEach { (k, v) -> put(k, v) } })
            .put("allCount", allCount)
            .put("readingSeconds", totalReadingSeconds)
            .put("lastReadBook", lastReadOut)
    }

    private fun statisticsSummary(payload: JSONObject): JSONObject {
        val period = jStr(payload, "period", "month").let { if (it in setOf("week", "month", "year", "all", "range")) it else "month" }
        val kind = jStr(payload, "kind", "all").let { if (it in setOf("all", "book", "paper")) it else "all" }
        val limit = integer(payload, "limit", 20, 60).coerceAtLeast(1)
        val offset = integer(payload, "offset", 0, 1_000_000)
        val bookOffset = integer(payload, "bookOffset", 0, 1_000_000)
        val dayBookOffset = integer(payload, "dayBookOffset", 0, 1_000_000)
        val cal = java.util.Calendar.getInstance()
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val today = sdf.format(cal.time)
        val anchor = jStr(payload, "anchor", "").takeIf { Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) } ?: today
        val calendarMonth = jStr(payload, "calendarMonth", "").takeIf { Regex("\\d{4}-\\d{2}").matches(it) } ?: anchor.take(7)
        val heatScope = jStr(payload, "heatmapYear", "recent")

        val settingsObj = runCatching {
            JSONObject(rows("SELECT json FROM native_core_settings WHERE id=1").singleOrNull()?.get("json") ?: "{}")
        }.getOrDefault(JSONObject())
        val lang = jStr(settingsObj, "language", "zh")
        val rawGoal = jDouble(settingsObj, "dailyGoalMinutes", 30.0).let { if (it.isFinite() && it >= 0) it else 0.0 }
        val goalMinutes = Math.round(rawGoal).toInt()
        val goalSeconds = goalMinutes * 60.0

        val base = statistics()
        val rawDaily = base.getJSONObject("daily")
        val filteredDaily = sortedMapOf<String, JSONObject>()
        var legacySeconds = 0.0
        var continueBook: Any? = JSONObject.NULL
        var continueTs = 0.0
        rows("SELECT id,title,format,last_read_at,reading_seconds FROM books").forEach { b ->
            legacySeconds += number(b["reading_seconds"])?.toDouble() ?: 0.0
            val lr = number(b["last_read_at"])?.toDouble() ?: 0.0
            if (lr > continueTs) {
                continueTs = lr
                val fmt = (b["format"] ?: "").lowercase(Locale.ROOT)
                val rPath = if (fmt in SUPPORTED_FORMATS) {
                    (if (fmt == "pdf") "/read-pdf/" else "/read/") + encodeUriSegment(b["id"] ?: "")
                } else {
                    JSONObject.NULL
                }
                continueBook = JSONObject().put("id", b["id"]).put("title", b["title"] ?: "").put("readerPath", rPath)
            }
        }

        for (day in rawDaily.keys()) {
            val entry = rawDaily.getJSONObject(day)
            if (kind == "all") {
                filteredDaily[day] = entry
            } else {
                val arr = entry.getJSONArray("books")
                val kept = JSONArray()
                var sum = 0.0
                for (i in 0 until arr.length()) {
                    val b = arr.getJSONObject(i)
                    if (jStr(b, "kind") == kind) {
                        kept.put(b)
                        sum += jDouble(b, "seconds", 0.0)
                    }
                }
                if (kept.length() > 0) {
                    filteredDaily[day] = JSONObject().put("seconds", sum).put("books", kept)
                }
            }
        }

        fun addDaysUtc(dayStr: String, delta: Int): String {
            val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            val p = dayStr.split('-')
            c.set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt(), 0, 0, 0)
            c.set(java.util.Calendar.MILLISECOND, 0)
            c.add(java.util.Calendar.DAY_OF_YEAR, delta)
            return String.format(Locale.US, "%04d-%02d-%02d", c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
        }

        fun dayOfWeekUtc(dayStr: String): Int {
            val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            val p = dayStr.split('-')
            c.set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt(), 0, 0, 0)
            return c.get(java.util.Calendar.DAY_OF_WEEK) - 1 // 0=Sun..6=Sat
        }

        fun daysInMonthUtc(year: Int, month: Int): Int {
            val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            c.set(year, month - 1, 1, 0, 0, 0)
            return c.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
        }

        fun periodBounds(pKind: String, anc: String): Pair<String, String> {
            val p = anc.split('-')
            val y = p[0].toInt()
            val m = p[1].toInt()
            return when (pKind) {
                "week" -> {
                    val back = (dayOfWeekUtc(anc) + 6) % 7
                    val start = addDaysUtc(anc, -back)
                    start to addDaysUtc(start, 6)
                }
                "year" -> String.format(Locale.US, "%04d-01-01", y) to String.format(Locale.US, "%04d-12-31", y)
                "all" -> "0000-01-01" to "9999-12-31"
                "range" -> jStr(payload, "from", "0000-01-01") to jStr(payload, "to", today)
                else -> String.format(Locale.US, "%04d-%02d-01", y, m) to String.format(Locale.US, "%04d-%02d-%02d", y, m, daysInMonthUtc(y, m))
            }
        }

        val (from, to) = periodBounds(period, anchor)
        val datesDesc = filteredDaily.keys.filter { it in from..to && jDouble(filteredDaily[it]!!, "seconds", 0.0) > 0.0 }.sortedDescending()
        var periodSeconds = 0.0
        var periodActiveDays = 0
        val periodBookTotals = LinkedHashMap<String, JSONObject>()
        for (d in datesDesc) {
            val e = filteredDaily[d]!!
            val sec = jDouble(e, "seconds", 0.0)
            periodSeconds += sec
            if (sec >= 60.0) periodActiveDays++
            val bArr = e.getJSONArray("books")
            for (i in 0 until bArr.length()) {
                val b = bArr.getJSONObject(i)
                val key = b.getString("key")
                val prev = periodBookTotals[key]
                if (prev != null) {
                    prev.put("seconds", jDouble(prev, "seconds", 0.0) + jDouble(b, "seconds", 0.0))
                } else {
                    periodBookTotals[key] = JSONObject(b.toString())
                }
            }
        }
        val sortedBooks = periodBookTotals.values.sortedByDescending { jDouble(it, "seconds", 0.0) }

        // Streaks & milestones over rawDaily
        var currentStreak = 0
        var cursor = if ((jObj(rawDaily, today)?.let { jDouble(it, "seconds", 0.0) } ?: 0.0) >= 60.0) today else addDaysUtc(today, -1)
        while ((jObj(rawDaily, cursor)?.let { jDouble(it, "seconds", 0.0) } ?: 0.0) >= 60.0) {
            currentStreak++
            cursor = addDaysUtc(cursor, -1)
        }
        var longestStreak = 0
        var runLen = 0
        var prevActive: String? = null
        var bestDay: JSONObject? = null
        for (d in rawDaily.keys().asSequence().sorted()) {
            val sec = jObj(rawDaily, d)?.let { jDouble(it, "seconds", 0.0) } ?: 0.0
            if (sec > 0.0 && (bestDay == null || sec > jDouble(bestDay, "seconds", 0.0))) {
                bestDay = JSONObject().put("day", d).put("seconds", sec)
            }
            if (sec >= 60.0) {
                runLen = if (prevActive != null && addDaysUtc(prevActive, 1) == d) runLen + 1 else 1
                if (runLen > longestStreak) longestStreak = runLen
                prevActive = d
            }
        }
        longestStreak = maxOf(longestStreak, currentStreak)

        val weekStart = addDaysUtc(today, -((dayOfWeekUtc(today) + 6) % 7))
        val weekArr = JSONArray()
        for (i in 0 until 7) {
            val wd = addDaysUtc(weekStart, i)
            val sec = jObj(rawDaily, wd)?.let { jDouble(it, "seconds", 0.0) } ?: 0.0
            val met = if (goalSeconds > 0) sec >= goalSeconds else sec >= 60.0
            val ratio = if (goalSeconds > 0) (sec / goalSeconds).coerceAtMost(1.0) else if (met) 1.0 else 0.0
            weekArr.put(JSONObject().put("day", wd).put("seconds", sec).put("ratio", ratio).put("met", met).put("future", wd > today).put("isToday", wd == today))
        }

        val yearsList = filteredDaily.keys.filter { (filteredDaily[it]?.let { d -> jDouble(d, "seconds", 0.0) } ?: 0.0) > 0.0 }.mapNotNull { it.take(4).toIntOrNull() }.distinct().sortedDescending()
        val trendArr = JSONArray()
        if (period == "year") {
            val yr = anchor.take(4)
            for (m in 1..12) {
                val prefix = String.format(Locale.US, "%s-%02d", yr, m)
                val sec = filteredDaily.entries.filter { it.key.startsWith(prefix) }.sumOf { jDouble(it.value, "seconds", 0.0) }
                trendArr.put(JSONObject().put("label", prefix).put("seconds", sec))
            }
        } else if (period == "week" || period == "month") {
            var cur = from
            var guard = 0
            while (cur <= to && guard++ < 40) {
                trendArr.put(JSONObject().put("label", cur).put("seconds", filteredDaily[cur]?.let { d -> jDouble(d, "seconds", 0.0) } ?: 0.0))
                cur = addDaysUtc(cur, 1)
            }
        } else {
            datesDesc.take(31).reversed().forEach { d ->
                trendArr.put(JSONObject().put("label", d).put("seconds", filteredDaily[d]?.let { o -> jDouble(o, "seconds", 0.0) } ?: 0.0))
            }
        }

        // Month calendar rows
        val calParts = calendarMonth.split('-')
        val cy = calParts[0].toInt()
        val cm = calParts[1].toInt()
        val lead = (dayOfWeekUtc(String.format(Locale.US, "%04d-%02d-01", cy, cm)) + 6) % 7
        val totalDaysInMonth = daysInMonthUtc(cy, cm)
        val calCells = ArrayList<Any?>()
        repeat(lead) { calCells.add(null) }
        for (d in 1..totalDaysInMonth) {
            val ds = String.format(Locale.US, "%04d-%02d-%02d", cy, cm, d)
            val sec = filteredDaily[ds]?.let { o -> jDouble(o, "seconds", 0.0) } ?: 0.0
            val met = sec >= (if (goalSeconds > 0) goalSeconds else 60.0)
            calCells.add(JSONObject().put("day", ds).put("seconds", sec).put("met", met))
        }
        while (calCells.size % 7 != 0) calCells.add(null)
        val calRows = JSONArray()
        for (i in calCells.indices step 7) {
            val row = JSONArray()
            for (j in 0 until 7) row.put(calCells[i + j] ?: JSONObject.NULL)
            calRows.put(row)
        }

        // Heatmap columns (53 weeks ending at heatEnd)
        val heatEnd = if (heatScope == "recent" || !Regex("\\d{4}").matches(heatScope)) today else "$heatScope-12-31"
        val lastOffset = (dayOfWeekUtc(heatEnd) + 6) % 7
        val lastWeekMon = addDaysUtc(heatEnd, -lastOffset)
        val firstHeatDay = addDaysUtc(lastWeekMon, -7 * 52)
        val heatCols = JSONArray()
        for (w in 0 until 53) {
            val col = JSONArray()
            for (i in 0 until 7) {
                val hd = addDaysUtc(firstHeatDay, w * 7 + i)
                val inScope = hd <= today && (heatScope == "recent" || hd.startsWith("$heatScope-"))
                if (inScope) {
                    col.put(JSONObject().put("day", hd).put("seconds", filteredDaily[hd]?.let { o -> jDouble(o, "seconds", 0.0) } ?: 0.0))
                } else {
                    col.put(JSONObject.NULL)
                }
            }
            heatCols.put(col)
        }

        val allBooksArr = base.getJSONArray("books")
        val topBook = if (allBooksArr.length() > 0) allBooksArr.getJSONObject(0) else JSONObject.NULL
        val marksObj =
            JSONObject()
                .put("totalSeconds", jDouble(base, "totalSeconds", 0.0))
                .put("activeDays", jInt(base, "activeDays", 0))
                .put("longestStreak", longestStreak)
                .put("bestDay", bestDay ?: JSONObject.NULL)
                .put("topBook", topBook)

        val daysSlice = JSONArray()
        datesDesc.drop(offset).take(limit).forEach { d ->
            daysSlice.put(JSONObject().put("day", d).put("seconds", filteredDaily[d]?.let { o -> jDouble(o, "seconds", 0.0) } ?: 0.0))
        }
        val booksSlice = JSONArray()
        sortedBooks.drop(bookOffset).take(limit).forEach { booksSlice.put(it) }

        val selectedDay = jStr(payload, "selectedDay", "").takeIf { Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) }
        val selectedDayObj =
            if (selectedDay != null) {
                val entry = filteredDaily[selectedDay]
                val sBooks = entry?.let { jArr(it, "books") } ?: JSONArray()
                val sSlice = JSONArray()
                for (i in dayBookOffset until minOf(sBooks.length(), dayBookOffset + limit)) sSlice.put(sBooks.getJSONObject(i))
                JSONObject()
                    .put("day", selectedDay)
                    .put("seconds", entry?.let { jDouble(it, "seconds", 0.0) } ?: 0.0)
                    .put("totalBooks", sBooks.length())
                    .put("offset", dayBookOffset)
                    .put("limit", limit)
                    .put("books", sSlice)
            } else {
                JSONObject.NULL
            }

        return JSONObject()
            .put("ok", true)
            .put("language", lang)
            .put("today", today)
            .put("goalMinutes", goalMinutes)
            .put("goalBefore", rawGoal)
            .put("legacySeconds", legacySeconds)
            .put("continueBook", continueBook)
            .put(
                "overview",
                JSONObject()
                    .put("todaySeconds", jObj(rawDaily, today)?.let { jDouble(it, "seconds", 0.0) } ?: 0.0)
                    .put("yesterdaySeconds", jObj(rawDaily, addDaysUtc(today, -1))?.let { jDouble(it, "seconds", 0.0) } ?: 0.0)
                    .put("streak", JSONObject().put("current", currentStreak).put("longest", longestStreak))
                    .put("milestones", marksObj)
                    .put("week", weekArr),
            )
            .put(
                "period",
                JSONObject()
                    .put("period", period)
                    .put("kind", kind)
                    .put("anchor", anchor)
                    .put("from", from)
                    .put("to", to)
                    .put("seconds", periodSeconds)
                    .put("activeDays", periodActiveDays)
                    .put("bookCount", sortedBooks.size)
                    .put("activeAverageSeconds", if (periodActiveDays > 0) periodSeconds / periodActiveDays else 0.0)
                    .put("comparison", JSONObject.NULL)
                    .put("years", JSONArray().apply { yearsList.forEach { put(it) } })
                    .put("trend", trendArr),
            )
            .put(
                "calendar",
                JSONObject()
                    .put("month", calendarMonth)
                    .put("rows", calRows)
                    .put("heatmapScope", heatScope)
                    .put("heatmap", heatCols),
            )
            .put("days", JSONObject().put("total", datesDesc.size).put("offset", offset).put("limit", limit).put("items", daysSlice))
            .put("books", JSONObject().put("total", sortedBooks.size).put("offset", bookOffset).put("limit", limit).put("items", booksSlice))
            .put("selectedDay", selectedDayObj)
    }

    private fun searchKnowledge(payload: JSONObject): JSONObject {
        val rawQuery = jStr(payload, "query", "").trim()
        val q = normalize(rawQuery)
        val cap = if (payload.has("limitPerGroup")) integer(payload, "limitPerGroup", 8, 50) else integer(payload, "limit", 8, 50)
        if (q.isEmpty()) {
            return JSONObject()
                .put("ok", true)
                .put("books", JSONArray())
                .put("annotations", JSONArray())
                .put("artifacts", JSONArray())
                .put("knowledge", JSONArray())
        }
        val booksArr = JSONArray()
        val bookMatchIds = ftsBookRowIds(q, booksFtsMode)
        if (bookMatchIds != null) {
            if (bookMatchIds.isNotEmpty()) {
                val slice = bookMatchIds.take(cap)
                val ph = slice.joinToString(",") { "?" }
                rows("SELECT $SLIM_BOOK_COLUMNS FROM books WHERE id IN ($ph)", slice).forEach { r ->
                    booksArr.put(bookDto(r))
                }
            }
        } else {
            val like = "%$rawQuery%"
            rows("SELECT $SLIM_BOOK_COLUMNS FROM books WHERE title LIKE ? OR author LIKE ? OR tags LIKE ? LIMIT $cap", listOf(like, like, like)).forEach { r ->
                booksArr.put(bookDto(r))
            }
        }

        val annsArr = JSONArray()
        val annMatchIds = ftsAnnotationRowIds(q, annotationsFtsMode)
        if (annMatchIds != null) {
            if (annMatchIds.isNotEmpty()) {
                val slice = annMatchIds.take(cap)
                val ph = slice.joinToString(",") { "?" }
                rows("$ANNOTATION_SELECT WHERE a.id IN ($ph)", slice).forEach { r ->
                    annsArr.put(annotationDto(r))
                }
            }
        } else {
            val like = "%$rawQuery%"
            rows("$ANNOTATION_SELECT WHERE a.text LIKE ? OR a.note LIKE ? ORDER BY a.created_at DESC LIMIT $cap", listOf(like, like)).forEach { r ->
                annsArr.put(annotationDto(r))
            }
        }

        val artArr = JSONArray()
        runCatching {
            val like = "%$rawQuery%"
            rows("SELECT id, book_id, kind, scope_key, title, content, citations_json, updated_at FROM ai_artifacts WHERE title LIKE ? OR content LIKE ? ORDER BY updated_at DESC LIMIT $cap", listOf(like, like)).forEach { r ->
                artArr.put(
                    JSONObject()
                        .put("id", r["id"])
                        .put("bookId", r["book_id"])
                        .put("kind", r["kind"])
                        .put("scopeKey", r["scope_key"])
                        .put("title", r["title"] ?: "")
                        .put("content", (r["content"] ?: "").take(300))
                        .put("citationsJson", r["citations_json"] ?: "[]")
                        .put("updatedAt", number(r["updated_at"]) ?: 0L),
                )
            }
        }

        val kArr = JSONArray()
        if (knowledgeFtsMode != "none") {
            runCatching {
                val terms = q.split(' ').filter { it.isNotEmpty() }
                if (knowledgeFtsMode != "trigram" || terms.all { it.length >= 3 }) {
                    val expr = terms.joinToString(" ") { ftsMatchToken(it) }
                    rows("SELECT kind, ref_id, book_id, title, body, anchor FROM knowledge_fts WHERE knowledge_fts MATCH ? LIMIT $cap", listOf(expr)).forEach { r ->
                        kArr.put(
                            JSONObject()
                                .put("kind", r["kind"])
                                .put("refId", r["ref_id"])
                                .put("bookId", r["book_id"])
                                .put("title", r["title"] ?: "")
                                .put("body", (r["body"] ?: "").take(240))
                                .put("anchor", r["anchor"] ?: ""),
                        )
                    }
                }
            }
        }

        return JSONObject()
            .put("ok", true)
            .put("ftsMode", booksFtsMode)
            .put("books", booksArr)
            .put("annotations", annsArr)
            .put("artifacts", artArr)
            .put("knowledge", kArr)
    }

    private fun aiArtifactList(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val bookId = jStr(payload, "bookId", "")
        val kind = jStr(payload, "kind", "")
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (bookId.isNotEmpty()) {
            where.add("book_id=?")
            args.add(bookId)
        }
        if (kind.isNotEmpty()) {
            where.add("kind=?")
            args.add(kind)
        }
        val sql =
            "SELECT * FROM ai_artifacts" +
                (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) +
                " ORDER BY updated_at DESC LIMIT 200"
        val items = JSONArray()
        rows(sql, args).forEach { r ->
            val body = r["content"] ?: ""
            items.put(
                JSONObject()
                    .put("id", r["id"])
                    .put("bookId", r["book_id"])
                    .put("kind", r["kind"])
                    .put("scopeKey", r["scope_key"])
                    .put("title", r["title"] ?: "")
                    .put("content", body)
                    .put("bodyMarkdown", body)
                    .put("citationsJson", r["citations_json"] ?: "[]")
                    .put("createdAt", number(r["created_at"]) ?: 0L)
                    .put("updatedAt", number(r["updated_at"]) ?: 0L),
            )
        }
        return JSONObject().put("ok", true).put("items", items)
    }

    private fun aiArtifactSave(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = jStr(payload, "id").ifBlank { java.util.UUID.randomUUID().toString() }
        val bookId = text(payload, "bookId", 4096)
        val kind = text(payload, "kind", 64)
        val scopeKey = jStr(payload, "scopeKey", "")
        val title = jStr(payload, "title", "").take(500)
        val rawContent = if (payload.has("content")) jStr(payload, "content", "") else jStr(payload, "bodyMarkdown", "")
        if (rawContent.isBlank() || rawContent.length > 512 * 1024) fail("invalid_payload")
        val content = rawContent
        val citationsJson = jStr(payload, "citationsJson", "[]")
        val now = System.currentTimeMillis()
        execute(
            "INSERT OR REPLACE INTO ai_artifacts(id, book_id, kind, scope_key, title, content, citations_json, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
            listOf(idVal, bookId, kind, scopeKey, title, content, citationsJson, jLong(payload, "createdAt", now), now),
        )
        return JSONObject().put("ok", true).put("id", idVal).put("updatedAt", now)
    }

    private fun aiArtifactDelete(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = id(payload)
        execute("DELETE FROM ai_artifacts WHERE id=?", listOf(idVal))
        return JSONObject().put("ok", true).put("removed", true)
    }

    private fun aiQueueEnqueue(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = jStr(payload, "id").ifBlank { java.util.UUID.randomUUID().toString() }
        val bookId = text(payload, "bookId", 4096)
        val kind = jStr(payload, "kind", "question").take(64)
        val payloadJson = jStr(payload, "payloadJson", "{}").take(65536)
        val now = System.currentTimeMillis()
        execute(
            "INSERT OR REPLACE INTO ai_task_queue(id, book_id, kind, payload_json, status, error_msg, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?)",
            listOf(idVal, bookId, kind, payloadJson, "pending", "", now, now),
        )
        return JSONObject().put("ok", true).put("id", idVal).put("updatedAt", now)
    }

    private fun aiQueueList(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val status = jStr(payload, "status", "").trim()
        val resultRows =
            if (status.isNotEmpty()) {
                rows(
                    "SELECT id, book_id, kind, payload_json, status, error_msg, created_at, updated_at FROM ai_task_queue WHERE status=? ORDER BY created_at ASC LIMIT 200",
                    listOf(status),
                )
            } else {
                rows(
                    "SELECT id, book_id, kind, payload_json, status, error_msg, created_at, updated_at FROM ai_task_queue ORDER BY created_at DESC LIMIT 200",
                )
            }
        val items = JSONArray()
        for (r in resultRows) {
            items.put(
                JSONObject()
                    .put("id", r["id"] ?: "")
                    .put("bookId", r["book_id"] ?: "")
                    .put("kind", r["kind"] ?: "question")
                    .put("payloadJson", r["payload_json"] ?: "{}")
                    .put("status", r["status"] ?: "pending")
                    .put("errorMsg", r["error_msg"] ?: "")
                    .put("createdAt", r["created_at"]?.toLongOrNull() ?: 0L)
                    .put("updatedAt", r["updated_at"]?.toLongOrNull() ?: 0L),
            )
        }
        return JSONObject().put("ok", true).put("items", items)
    }

    private fun aiQueueUpdate(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = id(payload)
        val status = text(payload, "status", 32)
        if (status !in setOf("pending", "done", "failed")) fail("invalid_payload")
        val errorMsg = jStr(payload, "errorMsg", "").take(500)
        val now = System.currentTimeMillis()
        execute(
            "UPDATE ai_task_queue SET status=?, error_msg=?, updated_at=? WHERE id=?",
            listOf(status, errorMsg, now, idVal),
        )
        return JSONObject().put("ok", true).put("id", idVal).put("status", status)
    }

    private fun aiQueueDelete(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = id(payload)
        execute("DELETE FROM ai_task_queue WHERE id=?", listOf(idVal))
        return JSONObject().put("ok", true).put("removed", true)
    }

    private fun srsCardDto(row: Map<String, String?>): JSONObject =
        JSONObject()
            .put("id", row["id"] ?: "")
            .put("bookId", row["book_id"] ?: "")
            .put("bookTitle", row["book_title"] ?: "")
            .put("front", row["front"] ?: "")
            .put("back", row["back"] ?: "")
            .put("locator", row["locator"] ?: "")
            .put("stability", row["stability"]?.toDoubleOrNull() ?: 1.0)
            .put("difficulty", row["difficulty"]?.toDoubleOrNull() ?: 5.0)
            .put("reps", row["reps"]?.toIntOrNull() ?: 0)
            .put("lapses", row["lapses"]?.toIntOrNull() ?: 0)
            .put("dueAt", row["due_at"]?.toLongOrNull() ?: 0L)
            .put("lastReviewAt", row["last_review_at"]?.toLongOrNull() ?: 0L)
            .put("updatedAt", row["updated_at"]?.toLongOrNull() ?: 0L)

    private fun srsCardListDue(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val nowMs = if (payload.has("nowMs")) payload.optLong("nowMs", System.currentTimeMillis()) else System.currentTimeMillis()
        val limit = payload.optInt("limit", 20).coerceIn(1, 100)
        val bookId = jStr(payload, "bookId", "").trim()
        val seedIfEmpty = payload.optBoolean("seedIfEmpty", true)

        if (seedIfEmpty) {
            val totalCount = rows("SELECT COUNT(*) AS cnt FROM srs_cards").singleOrNull()?.get("cnt")?.toIntOrNull() ?: 0
            if (totalCount == 0) {
                val annRows =
                    rows(
                        "SELECT id, book_id, text, note, cfi FROM annotations " +
                            "WHERE LENGTH(TRIM(COALESCE(text, '') || COALESCE(note, ''))) > 0 " +
                            "ORDER BY created_at DESC LIMIT 12",
                    )
                for (a in annRows) {
                    val annId = a["id"] ?: continue
                    val bid = a["book_id"] ?: continue
                    val rawText = a["text"].orEmpty().trim()
                    val rawNote = a["note"].orEmpty().trim()
                    val front = rawText.ifBlank { rawNote }.take(600)
                    if (front.isBlank()) continue
                    val back =
                        if (rawText.isNotBlank() && rawNote.isNotBlank()) {
                            rawNote.take(800)
                        } else {
                            "回溯原文上下文，尝试用一句话复述核心论据。"
                        }
                    execute(
                        "INSERT OR IGNORE INTO srs_cards(id, book_id, front, back, locator, stability, difficulty, reps, lapses, due_at, last_review_at, updated_at) " +
                            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        listOf("ann:$annId", bid, front, back, a["cfi"].orEmpty(), 1.0, 5.0, 0, 0, nowMs, 0L, nowMs),
                    )
                }
            }
        }

        val countSql =
            if (bookId.isNotEmpty()) {
                "SELECT COUNT(*) AS cnt FROM srs_cards WHERE book_id=? AND due_at<=?"
            } else {
                "SELECT COUNT(*) AS cnt FROM srs_cards WHERE due_at<=?"
            }
        val countArgs = if (bookId.isNotEmpty()) listOf(bookId, nowMs.toString()) else listOf(nowMs.toString())
        val totalDue = rows(countSql, countArgs).singleOrNull()?.get("cnt")?.toIntOrNull() ?: 0

        val listSql =
            if (bookId.isNotEmpty()) {
                "SELECT s.*, COALESCE(b.title, '') AS book_title FROM srs_cards s LEFT JOIN books b ON b.id=s.book_id " +
                    "WHERE s.book_id=? AND s.due_at<=? ORDER BY s.due_at ASC, s.updated_at DESC LIMIT $limit"
            } else {
                "SELECT s.*, COALESCE(b.title, '') AS book_title FROM srs_cards s LEFT JOIN books b ON b.id=s.book_id " +
                    "WHERE s.due_at<=? ORDER BY s.due_at ASC, s.updated_at DESC LIMIT $limit"
            }
        val listRows = rows(listSql, countArgs)
        val cards = JSONArray()
        for (r in listRows) cards.put(srsCardDto(r))
        return JSONObject().put("ok", true).put("totalDue", totalDue).put("cards", cards)
    }

    private fun srsCardUpsert(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = jStr(payload, "id").ifBlank { java.util.UUID.randomUUID().toString() }
        val bookId = text(payload, "bookId", 4096)
        val front = text(payload, "front", 2000)
        val back = jStr(payload, "back", "").take(4000)
        val locator = jStr(payload, "locator", "").take(2048)
        val now = System.currentTimeMillis()
        val stability = payload.optDouble("stability", 1.0).let { if (it.isFinite() && it >= 0.25) it else 1.0 }
        val difficulty = payload.optDouble("difficulty", 5.0).let { if (it.isFinite()) it.coerceIn(1.0, 10.0) else 5.0 }
        val reps = payload.optInt("reps", 0).coerceAtLeast(0)
        val lapses = payload.optInt("lapses", 0).coerceAtLeast(0)
        val dueAt = if (payload.has("dueAt")) payload.optLong("dueAt", now) else now
        val lastReviewAt = payload.optLong("lastReviewAt", 0L).coerceAtLeast(0L)
        val updatedAt = if (payload.has("updatedAt")) payload.optLong("updatedAt", now) else now
        execute(
            "INSERT OR REPLACE INTO srs_cards(id, book_id, front, back, locator, stability, difficulty, reps, lapses, due_at, last_review_at, updated_at) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
            listOf(idVal, bookId, front, back, locator, stability, difficulty, reps, lapses, dueAt, lastReviewAt, updatedAt),
        )
        return JSONObject().put("ok", true).put("id", idVal).put("updatedAt", updatedAt)
    }

    private fun srsCardReview(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = id(payload)
        val rating = payload.optInt("rating", 0)
        if (rating !in 1..4) fail("invalid_payload")
        val nowMs = if (payload.has("nowMs")) payload.optLong("nowMs", System.currentTimeMillis()) else System.currentTimeMillis()
        val existing =
            rows(
                "SELECT s.*, COALESCE(b.title, '') AS book_title FROM srs_cards s LEFT JOIN books b ON b.id=s.book_id WHERE s.id=?",
                listOf(idVal),
            ).singleOrNull() ?: fail("not_found")

        val s = (existing["stability"]?.toDoubleOrNull() ?: 1.0).coerceAtLeast(0.25)
        val d = (existing["difficulty"]?.toDoubleOrNull() ?: 5.0).coerceIn(1.0, 10.0)
        val reps = (existing["reps"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val lapses = (existing["lapses"]?.toIntOrNull() ?: 0).coerceAtLeast(0)

        val hardStability = (s * 1.2).coerceAtLeast(1.0)
        val hardInterval = Math.round(hardStability).toInt().coerceAtLeast(1)
        val baseGood = if (reps == 0) (s * 2.0).coerceAtLeast(2.0) else (s * (2.5 - 0.12 * d).coerceAtLeast(1.4)).coerceAtLeast(2.0)
        val goodInterval = Math.round(baseGood).toInt().coerceAtLeast(hardInterval + 1)
        val baseEasy = (s * (3.4 - 0.12 * d).coerceAtLeast(2.0)).coerceAtLeast(4.0)
        val easyInterval = Math.round(baseEasy).toInt().coerceAtLeast(goodInterval + 1)

        var nextS = s
        var nextD = d
        var nextReps = reps
        var nextLapses = lapses
        var intervalDays = 0.25
        when (rating) {
            1 -> {
                nextLapses = lapses + 1
                nextReps = 0
                nextD = (d + 1.2).coerceIn(1.0, 10.0)
                nextS = (s * 0.4).coerceAtLeast(0.25)
                intervalDays = 0.25
            }
            2 -> {
                nextReps = reps + 1
                nextD = (d + 0.4).coerceIn(1.0, 10.0)
                nextS = hardStability
                intervalDays = hardInterval.toDouble()
            }
            3 -> {
                nextReps = reps + 1
                nextD = (d - 0.1).coerceIn(1.0, 10.0)
                intervalDays = goodInterval.toDouble()
                nextS = baseGood.coerceAtLeast(intervalDays)
            }
            else -> {
                nextReps = reps + 1
                nextD = (d - 0.6).coerceIn(1.0, 10.0)
                intervalDays = easyInterval.toDouble()
                nextS = baseEasy.coerceAtLeast(intervalDays)
            }
        }
        val roundedS = Math.round(nextS * 100.0) / 100.0
        val roundedD = Math.round(nextD * 100.0) / 100.0
        val dueAt = nowMs + Math.round(intervalDays * 86_400_000.0)
        execute(
            "UPDATE srs_cards SET stability=?, difficulty=?, reps=?, lapses=?, due_at=?, last_review_at=?, updated_at=? WHERE id=?",
            listOf(roundedS, roundedD, nextReps, nextLapses, dueAt, nowMs, nowMs, idVal),
        )
        val updated =
            rows(
                "SELECT s.*, COALESCE(b.title, '') AS book_title FROM srs_cards s LEFT JOIN books b ON b.id=s.book_id WHERE s.id=?",
                listOf(idVal),
            ).singleOrNull() ?: existing
        return JSONObject().put("ok", true).put("intervalDays", intervalDays).put("card", srsCardDto(updated))
    }

    private fun srsCardDelete(payload: JSONObject): JSONObject {
        ensureAdditiveSchema()
        val idVal = id(payload)
        execute("DELETE FROM srs_cards WHERE id=?", listOf(idVal))
        return JSONObject().put("ok", true).put("removed", true)
    }

    private fun identity(
        before: JSONObject,
        current: JSONObject,
        keys: List<String>,
    ) {
        for (key in keys) {
            if (!before.has(key)) fail("invalid_payload")
            if (!equal(before.get(key), current.get(key))) fail("write_conflict")
        }
    }

    private fun legacyTags(value: Any?): JSONArray {
        if (value !is JSONArray || value.length() > 1024) fail("invalid_classification")
        for (i in 0 until value.length()) {
            val s = value.get(i) as? String ?: fail("invalid_classification")
            if (s.trim().isEmpty() || s.length > 500 || CONTROL.containsMatchIn(s)) fail("invalid_classification")
        }
        return value
    }

    private fun fields(
        obj: JSONObject,
        allowed: Set<String>,
        required: Set<String> = allowed,
    ) {
        val keys = obj.keys().asSequence().toSet()
        if (!allowed.containsAll(keys) || !keys.containsAll(required)) fail("invalid_classification")
    }

    private fun classText(value: Any?): String {
        val s = value as? String ?: fail("invalid_classification")
        // Reject rather than silently canonicalize: manual/locked values must not be rewritten as a side effect.
        if (s.isEmpty() || s.length > 80 || CONTROL.containsMatchIn(s) || s != normalizeSpaces(s) ||
            s in ALIASES
        ) {
            fail("invalid_classification")
        }
        return s
    }

    private fun classTag(
        value: Any?,
        category: Boolean = false,
    ): JSONObject {
        val tag = value as? JSONObject ?: fail("invalid_classification")
        fields(tag, setOf("value", "locked", "source"))
        val s = classText(tag.get("value"))
        if (tag.get("locked") !is Boolean || tag.get("source") !in listOf("manual", "ai")) fail("invalid_classification")
        if (category) {
            if (!CATEGORIES.containsKey(s)) fail("invalid_classification")
        } else if (EXCLUDED.matches(s)) {
            fail("invalid_classification")
        }
        return tag
    }

    private fun validateClassification(c: JSONObject) {
        fields(c, setOf("version", "revision", "category", "topics", "feature", "facets", "legacyTags"))
        if (!equal(c.get("version"), 1)) fail("invalid_classification")
        val revision = c.get("revision") as? Number ?: fail("invalid_classification")
        if (!revision.toDouble().isFinite() || revision.toDouble() < 0 || revision.toDouble() > 9007199254740991.0 ||
            revision.toDouble() % 1 != 0.0
        ) {
            fail("invalid_classification")
        }
        val topics = c.get("topics") as? JSONArray ?: fail("invalid_classification")
        if (topics.length() > 3) fail("invalid_classification")
        val values = (0 until topics.length()).map { classTag(topics.get(it)).getString("value") }
        for (i in values.indices) {
            for (j in 0 until i) {
                val a = values[i]
                val b = values[j]
                if (a == b || a.startsWith("$b/") || b.startsWith("$a/") ||
                    TOPIC_PATHS.any { a in it && b in it }
                ) {
                    fail("invalid_classification")
                }
            }
        }
        val category = if (c.isNull("category")) null else classTag(c.get("category"), true).getString("value")
        val feature = if (c.isNull("feature")) null else classTag(c.get("feature")).getString("value")
        if (feature != null && feature in values) fail("invalid_classification")
        if (category != null &&
            (values + listOfNotNull(feature)).any {
                it.lowercase(Locale.ROOT) in
                    listOf(category.lowercase(Locale.ROOT), CATEGORIES.getValue(category).lowercase(Locale.ROOT))
            }
        ) {
            fail("invalid_classification")
        }
        val facets = c.get("facets") as? JSONObject ?: fail("invalid_classification")
        fields(facets, setOf("audience", "textbook", "ancientText", "workCountry", "workPeriod"), emptySet())
        for (key in facets.keys()) {
            val v = facets.get(key)
            if (key == "textbook" || key == "ancientText") {
                if (v !is Boolean) fail("invalid_classification")
            } else if (classText(v).lowercase(Locale.ROOT) in listOf("未知", "不详", "不明", "unknown", "n/a")) {
                fail("invalid_classification")
            }
        }
        legacyTags(c.get("legacyTags"))
    }

    private fun requireManualEdits(
        old: JSONObject?,
        next: JSONObject,
    ) {
        for (key in listOf("category", "feature")) {
            val tag = if (next.isNull(key)) null else next.getJSONObject(key)
            if (tag != null && !equal(tag, old?.get(key))) manual(tag)
        }
        val previous = old?.getJSONArray("topics")
        val topics = next.getJSONArray("topics")
        for (i in 0 until topics.length()) {
            val tag = topics.getJSONObject(i)
            if (previous == null || (0 until previous.length()).none { equal(previous.get(it), tag) }) manual(tag)
        }
    }

    private fun manual(tag: JSONObject) {
        if (tag.getString("source") != "manual" || !tag.getBoolean("locked")) fail("manual_classification_required")
    }

    private fun classificationTags(c: JSONObject): JSONArray {
        val result = JSONArray()
        if (!c.isNull("category")) result.put(CATEGORIES.getValue(c.getJSONObject("category").getString("value")))
        val topics = c.getJSONArray("topics")
        for (i in 0 until topics.length()) result.put(topics.getJSONObject(i).getString("value"))
        if (!c.isNull("feature")) result.put(c.getJSONObject("feature").getString("value"))
        return result
    }

    companion object {
        @Volatile private var fts5Probed = false
        @Volatile private var fts5Supported = true

        private fun jStr(o: JSONObject, k: String, def: String = ""): String =
            if (o.has(k) && !o.isNull(k)) (o.get(k)?.toString() ?: def) else def

        private fun jDouble(o: JSONObject, k: String, def: Double = 0.0): Double {
            if (!o.has(k) || o.isNull(k)) return def
            return when (val v = o.get(k)) {
                is Number -> v.toDouble()
                is String -> v.toDoubleOrNull() ?: def
                else -> def
            }
        }

        private fun jInt(o: JSONObject, k: String, def: Int = 0): Int = jDouble(o, k, def.toDouble()).toInt()

        private fun jLong(o: JSONObject, k: String, def: Long = 0L): Long = jDouble(o, k, def.toDouble()).toLong()

        private fun jBool(o: JSONObject, k: String, def: Boolean = false): Boolean {
            if (!o.has(k) || o.isNull(k)) return def
            return when (val v = o.get(k)) {
                is Boolean -> v
                is String -> v.equals("true", ignoreCase = true)
                else -> def
            }
        }

        private fun jObj(o: JSONObject, k: String): JSONObject? =
            if (o.has(k) && !o.isNull(k)) o.get(k) as? JSONObject else null

        private fun jArr(o: JSONObject, k: String): JSONArray? =
            if (o.has(k) && !o.isNull(k)) o.get(k) as? JSONArray else null

        private fun jArrStr(a: JSONArray, i: Int): String =
            if (i in 0 until a.length()) (a.get(i)?.toString() ?: "") else ""

        private fun encodeUriSegment(raw: String): String =
            java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20")

        private fun fail(code: String): Nothing = throw NativeStateFailure(code)

        private fun id(p: JSONObject) = text(p, "id", 4096).also { if (it.isEmpty()) fail("invalid_payload") }

        private fun text(
            p: JSONObject,
            key: String,
            max: Int,
        ): String =
            (p.get(key) as? String ?: fail("invalid_payload")).also {
                if (it.length >
                    max ||
                    it.contains('\u0000')
                ) {
                    fail("invalid_payload")
                }
            }

        private fun integer(
            p: JSONObject,
            key: String,
            default: Int,
            max: Int,
        ): Int {
            if (!p.has(key)) return default
            val n = (p.get(key) as? Number)?.toDouble() ?: fail("invalid_payload")
            if (!n.isFinite() || n < 0 || n > max || n % 1 != 0.0) fail("invalid_payload")
            return n.toInt()
        }

        private fun number(raw: String?): Number? {
            if (raw == null) return null
            return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fail("library_schema_mismatch")
        }

        private fun equal(
            a: Any?,
            b: Any?,
        ): Boolean {
            if (a == null || a == JSONObject.NULL) return b == null || b == JSONObject.NULL
            if (a is Number && b is Number) return a.toDouble() == b.toDouble()
            if (a is JSONObject && b is JSONObject) {
                val keys = a.keys().asSequence().toSet()
                return keys == b.keys().asSequence().toSet() && keys.all { equal(a.get(it), b.get(it)) }
            }
            if (a is JSONArray &&
                b is JSONArray
            ) {
                return a.length() == b.length() && (0 until a.length()).all { equal(a.get(it), b.get(it)) }
            }
            return a == b
        }

        private fun normalizeSpaces(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).replace(Regex("[\\s\\p{Z}]+"), " ").trim()

        private fun normalize(s: String) = normalizeSpaces(s).lowercase(Locale.ROOT)

        private val STATUSES = setOf("unmarked", "wanted", "reading", "paused", "finished", "abandoned")
        private val COLORS = setOf("yellow", "green", "blue", "red")
        private val CONTROL = Regex("[\\u0000-\\u001f\\u007f]")
        private val JSON_FIELDS = setOf("tags", "classification", "sourceRef")
        private val NUMBERS = setOf("addedAt", "lastReadAt", "progress", "readingSeconds", "pinnedAt")
        private val EDITABLE_BOOK =
            setOf(
                "title",
                "author",
                "description",
                "language",
                "publisher",
                "publicationDate",
                "kind",
                "readingStatus",
                "pinnedAt",
                "tags",
                "classification",
            )
        private val BOOK_COLUMNS =
            linkedMapOf(
                "id" to "id",
                "title" to "title",
                "author" to "author",
                "format" to "format",
                "fileName" to "file_name",
                "description" to "description",
                "language" to "language",
                "publisher" to "publisher",
                "publicationDate" to "publication_date",
                "sourceRef" to "source_ref",
                "fileAvailability" to "file_availability",
                "tags" to "tags",
                "classification" to "classification",
                "addedAt" to "added_at",
                "lastReadAt" to "last_read_at",
                "location" to "location",
                "progress" to "progress",
                "source" to "source",
                "readingStatus" to "reading_status",
                "readingSeconds" to "reading_seconds",
                "pinnedAt" to "pinned_at",
                "kind" to "kind",
            )
        private val ANNOTATION_COLUMNS =
            linkedMapOf(
                "id" to "id",
                "bookId" to "book_id",
                "kind" to "kind",
                "cfi" to "cfi",
                "text" to "text",
                "note" to "note",
                "color" to "color",
                "createdAt" to "created_at",
            )
        private const val SLIM_BOOK_COLUMNS =
            "id,title,author,format,file_name,language,publisher,publication_date,source_ref,file_availability,tags,classification,added_at,last_read_at,progress,source,reading_status,reading_seconds,pinned_at,kind,has_cover"
        private val SUPPORTED_FORMATS = setOf("epub", "mobi", "pdf", "txt", "md", "markdown")
        private val FORMAT_LABELS =
            mapOf(
                "epub" to "EPUB",
                "pdf" to "PDF",
                "mobi" to "MOBI",
                "txt" to "TXT",
                "md" to "Markdown",
                "markdown" to "Markdown",
            )
        private const val ANNOTATION_SELECT = "SELECT a.*,b.title AS book_title,b.author AS book_author FROM annotations a LEFT JOIN books b ON b.id=a.book_id"
        private val SCHEMA =
            mapOf(
                "books" to BOOK_COLUMNS.values.toSet() + "has_cover",
                "annotations" to ANNOTATION_COLUMNS.values.toSet(),
                "booklists" to setOf("id", "name", "created_at", "updated_at"),
                "booklist_items" to setOf("booklist_id", "book_id", "added_at"),
                "native_core_settings" to setOf("id", "revision", "json"),
                "native_core_migration" to setOf("id", "state"),
                "native_core_reading" to setOf("key", "seconds", "json"),
                "native_core_hashes" to setOf("book_id", "hash"),
            )
        private val CATEGORIES =
            linkedMapOf(
                "literature-language" to "文学与语言",
                "history-archaeology" to "历史与考古",
                "biography-memoir" to "传记与回忆",
                "philosophy-religion" to "哲学与宗教",
                "society-politics-law" to "社会政治与法律",
                "economics-finance" to "经济与金融",
                "business-management" to "商业与管理",
                "psychology-cognition" to "心理与认知",
                "education-learning" to "教育与学习",
                "computing-ai" to "计算机与AI",
                "science-mathematics" to "自然科学与数学",
                "engineering-industry" to "工程与产业技术",
                "medicine-health" to "医学与健康",
                "arts-design" to "艺术与设计",
                "life-leisure" to "生活与休闲",
                "general-reference" to "综合参考",
            )
        private val ALIASES = setOf("AI", "ai", "Artificial Intelligence", "科幻小说", "科学幻想", "心理学", "天文", "数学教材", "中医学", "Machine Learning")
        private val EXCLUDED =
            Regex(
                "(?:中文|英文|英语|汉语|简体|繁体|电子书|纸质书|EPUB|PDF|TXT|MOBI|精装|平装|未读|在读|已读|读完|暂停|畅销|畅销书|经典|必读|推荐|豆瓣高分|作者|教材|教科书|儿童|古籍)",
                RegexOption.IGNORE_CASE,
            )
        private val TOPIC_PATHS = listOf(setOf("人工智能", "机器学习", "深度学习"), setOf("天文学", "宇宙学"), setOf("中医", "中医基础理论"))
    }
}
