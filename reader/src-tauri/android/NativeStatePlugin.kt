package io.pagewise.reader

import android.app.Activity
import app.tauri.annotation.Command
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** App-scoped short SQLite requests. Activity destruction never reports an in-flight commit as cancelled. */
@TauriPlugin
class NativeStatePlugin(
    private val activity: Activity,
) : Plugin(activity) {
    companion object {
        private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(32))
        private var cachedSqlKey: String? = null
        private var cachedSqlDb: NativeSqlDatabase? = null
        private var cachedStateKey: String? = null
        private var cachedStateStore: NativeStateStore? = null

        private fun resetCaches() {
            cachedSqlDb?.let { runCatching { it.close() } }
            cachedSqlDb = null
            cachedSqlKey = null
            cachedStateStore?.let { runCatching { it.close() } }
            cachedStateStore = null
            cachedStateKey = null
        }
    }

    @Command
    fun state(invoke: Invoke) {
        val args = invoke.getArgs()
        val action = args.optString("action")
        val payload = args.optJSONObject("payload") ?: JSONObject()
        val requestedRoot = if (args.has("libraryRoot")) args.getString("libraryRoot") else null
        val context = activity.applicationContext
        try {
            executor.execute {
                try {
                    val located =
                        context
                            .getSharedPreferences(
                                "pagewise-native-state-location",
                                android.content.Context.MODE_PRIVATE,
                            ).getString("root", null)
                    val root = requestedRoot ?: located.orEmpty()
                    val directory = if (root.isEmpty()) context.dataDir else java.io.File(root)
                    val cacheKey = "${located ?: "<null>"}|${requestedRoot ?: "<null>"}"
                    val result =
                        CanonicalDatabase.protect(CanonicalDatabase.resolveDatabaseFile(directory)) {
                            if (action.startsWith("sql.")) {
                                if (action == "sql.initialize") {
                                    resetCaches()
                                    NativeSqlDatabase(context, requestedRoot, true).use { it.command(action, payload) }
                                } else if (located != null) {
                                    if (cachedSqlKey != cacheKey || cachedSqlDb == null) {
                                        cachedSqlDb?.let { runCatching { it.close() } }
                                        cachedSqlDb = null
                                        cachedSqlKey = null
                                        cachedSqlDb = NativeSqlDatabase(context, requestedRoot, false)
                                        cachedSqlKey = cacheKey
                                    }
                                    cachedSqlDb!!.command(action, payload)
                                } else {
                                    NativeSqlDatabase(context, requestedRoot, false).use { it.command(action, payload) }
                                }
                            } else if (located != null && !action.startsWith("migrate")) {
                                if (cachedStateKey != cacheKey || cachedStateStore == null) {
                                    cachedStateStore?.let { runCatching { it.close() } }
                                    cachedStateStore = null
                                    cachedStateKey = null
                                    cachedStateStore = NativeStateStore(context, requestedRoot)
                                    cachedStateKey = cacheKey
                                }
                                cachedStateStore!!.command(action, payload)
                            } else {
                                resetCaches()
                                NativeStateStore(context, requestedRoot).use { it.command(action, payload) }
                            }
                        }
                    invoke.resolve(JSObject(result.toString()))
                } catch (error: Exception) {
                    resetCaches()
                    val code =
                        if (error is CanonicalDatabaseFailure) {
                            error.code
                        } else if (error is NativeStateFailure) {
                            error.code
                        } else if (error is org.json.JSONException) {
                            "invalid_payload"
                        } else {
                            "native_state_error"
                        }
                    // Never include settings, credentials, row contents or SQL bindings in logs/errors.
                    invoke.reject(code, code)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            invoke.reject("busy", "busy")
        }
    }

    @Command
    fun library(invoke: Invoke) {
        val args = invoke.getArgs()
        val command = args.optString("command")
        if (command !in ALLOWED_LIBRARY_COMMANDS) {
            invoke.reject("unsupported_command", "unsupported_command")
            return
        }
        val payload = args.optJSONObject("payload") ?: JSONObject()
        val context = activity.applicationContext
        try {
            executor.execute {
                try {
                    val located =
                        context
                            .getSharedPreferences(
                                "pagewise-native-state-location",
                                android.content.Context.MODE_PRIVATE,
                            ).getString("root", null)
                    val root = located.orEmpty()
                    val directory = if (root.isEmpty()) context.dataDir else java.io.File(root)
                    val result =
                        CanonicalDatabase.protect(CanonicalDatabase.resolveDatabaseFile(directory)) {
                            NativeLibraryRepository(context).use { it.command(command, payload) }
                        }
                    invoke.resolve(JSObject(result.toString()))
                } catch (error: Exception) {
                    val code =
                        if (error is CanonicalDatabaseFailure) {
                            error.code
                        } else if (error is NativeStateFailure) {
                            error.code
                        } else if (error is org.json.JSONException) {
                            "invalid_payload"
                        } else {
                            "native_library_error"
                        }
                    invoke.reject(code, code)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            invoke.reject("busy", "busy")
        }
    }
}

private val ALLOWED_LIBRARY_COMMANDS =
    setOf(
        "searchKnowledge",
        "aiArtifactList",
        "aiArtifactSave",
        "aiArtifactDelete",
        "aiQueueEnqueue",
        "aiQueueList",
        "aiQueueUpdate",
        "aiQueueDelete",
        "srsCardListDue",
        "srsCardUpsert",
        "srsCardReview",
        "srsCardDelete",
    )
