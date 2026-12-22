package com.smartdialerpro.android.data

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Connection to Sam's hosted SmartDialer server
 * (https://smartdialer-rlb0.onrender.com).
 *
 * The server is the account authority: login issues a session, the admin
 * dashboard can suspend / force-logout / message the app, and call stats
 * are reported back. Polling is foreground-only (started/stopped by
 * MainActivity) so the dialer costs nothing in the background.
 *
 * The password is never stored. Only username + session_id + a stable
 * per-install device_id are kept.
 */

enum class ServerErrorKind { INVALID_CREDENTIALS, USER_NOT_FOUND, SUSPENDED, NETWORK, SERVER }

class ServerException(val kind: ServerErrorKind, message: String) : Exception(message)

data class LoginResult(val sessionId: String, val deviceId: String)
data class ValidateResult(val status: String, val sessionValid: Boolean)
data class ServerCommand(val id: String, val type: String, val payload: String)

sealed interface AccountState {
    data class LoggedOut(val message: String? = null) : AccountState
    data class Active(val username: String, val online: Boolean) : AccountState
    data class Suspended(val username: String, val reason: String?) : AccountState
}

object ServerApi {
    const val BASE_URL = "https://smartdialer-rlb0.onrender.com"

    // Render free tier cold-starts; login gets a generous window.
    private const val LOGIN_TIMEOUT_MS = 60_000
    private const val NORMAL_TIMEOUT_MS = 20_000

    suspend fun login(username: String, password: String, deviceId: String): LoginResult {
        val device = JSONObject()
            .put("device_id", deviceId)
            .put("model", Build.MODEL ?: "")
            .put("manufacturer", Build.MANUFACTURER ?: "")
            .put("android", Build.VERSION.RELEASE ?: "")
            .put("app", "SmartDialer2")
        val body = JSONObject()
            .put("username", username)
            .put("password", password)
            .put("device", device)
        val (code, json) = postJson("/api/auth/login", body, LOGIN_TIMEOUT_MS)
        return parseLoginResponse(code, json, deviceId)
    }

    suspend fun validate(username: String, sessionId: String, deviceId: String): ValidateResult {
        val body = JSONObject()
            .put("username", username)
            .put("session_id", sessionId)
            .put("device_id", deviceId)
        val (code, json) = postJson("/api/session/validate", body, NORMAL_TIMEOUT_MS)
        return parseValidateResponse(code, json)
    }

    suspend fun heartbeat(username: String, sessionId: String) {
        val body = JSONObject().put("username", username).put("session_id", sessionId)
        val (code, json) = postJson("/api/device/heartbeat", body, NORMAL_TIMEOUT_MS)
        if (code !in 200..299 || json?.optBoolean("success") != true) {
            throw ServerException(ServerErrorKind.SERVER, json?.optString("message") ?: "Server error")
        }
    }

    suspend fun pendingCommands(username: String): List<ServerCommand> {
        val path = "/api/commands/pending?username=" + URLEncoder.encode(username, "UTF-8")
        val (code, json) = getJson(path, NORMAL_TIMEOUT_MS)
        return parseCommandsResponse(code, json)
    }

    suspend fun reportCall(username: String, callType: String, number: String, durationSecs: Int, simSlot: Int) {
        val body = JSONObject()
            .put("username", username)
            .put("call_type", callType)
            .put("number", number)
            .put("duration", durationSecs)
            .put("sim_slot", simSlot)
        val (code, json) = postJson("/api/call/report", body, NORMAL_TIMEOUT_MS)
        if (code == 404) throw ServerException(ServerErrorKind.USER_NOT_FOUND, "User not found")
        if (code !in 200..299 || json?.optBoolean("success") != true) {
            throw ServerException(ServerErrorKind.SERVER, json?.optString("message") ?: "Server error")
        }
    }

    // ---- pure response parsing (unit-tested) ----

    fun parseLoginResponse(code: Int, json: JSONObject?, fallbackDeviceId: String): LoginResult {
        if (code in 200..299 && json?.optBoolean("success") == true) {
            val sessionId = json.optString("session_id")
            if (sessionId.isBlank()) throw ServerException(ServerErrorKind.SERVER, "Server did not return a session.")
            return LoginResult(sessionId, json.optString("device_id").ifBlank { fallbackDeviceId })
        }
        val message = json?.optString("message").orEmpty()
        throw when {
            code == 401 -> ServerException(ServerErrorKind.INVALID_CREDENTIALS, "Incorrect username or password.")
            code == 404 -> ServerException(ServerErrorKind.USER_NOT_FOUND, "This username does not exist. Ask the admin to create your account.")
            code == 403 -> ServerException(ServerErrorKind.SUSPENDED, message.ifBlank { "This account is suspended." })
            code == 400 -> ServerException(ServerErrorKind.INVALID_CREDENTIALS, message.ifBlank { "Enter your username and password." })
            else -> ServerException(ServerErrorKind.SERVER, message.ifBlank { "Server error ($code). Try again." })
        }
    }

    fun parseValidateResponse(code: Int, json: JSONObject?): ValidateResult {
        if (code !in 200..299 || json?.optBoolean("success") != true) {
            throw ServerException(ServerErrorKind.SERVER, json?.optString("message") ?: "Server error ($code)")
        }
        return ValidateResult(
            status = json.optString("status", "ACTIVE").uppercase(),
            sessionValid = json.optBoolean("session_valid", false)
        )
    }

    fun parseCommandsResponse(code: Int, json: JSONObject?): List<ServerCommand> {
        if (code !in 200..299 || json?.optBoolean("success") != true) {
            throw ServerException(ServerErrorKind.SERVER, json?.optString("message") ?: "Server error ($code)")
        }
        val arr = json.optJSONArray("commands") ?: return emptyList()
        val out = ArrayList<ServerCommand>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                ServerCommand(
                    id = o.optString("id"),
                    type = o.optString("type").uppercase(),
                    payload = o.optString("payload")
                )
            )
        }
        return out
    }

    // ---- HTTP ----

    private suspend fun postJson(path: String, body: JSONObject, timeoutMs: Int): Pair<Int, JSONObject?> =
        withContext(Dispatchers.IO) {
            val conn = open(path, timeoutMs)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                readResponse(conn)
            } catch (e: IOException) {
                throw ServerException(ServerErrorKind.NETWORK, "Could not reach the server. Check your internet and try again.")
            } finally {
                conn.disconnect()
            }
        }

    private suspend fun getJson(path: String, timeoutMs: Int): Pair<Int, JSONObject?> =
        withContext(Dispatchers.IO) {
            val conn = open(path, timeoutMs)
            try {
                conn.requestMethod = "GET"
                readResponse(conn)
            } catch (e: IOException) {
                throw ServerException(ServerErrorKind.NETWORK, "Could not reach the server. Check your internet and try again.")
            } finally {
                conn.disconnect()
            }
        }

    private fun open(path: String, timeoutMs: Int): HttpURLConnection {
        val conn = URL(BASE_URL + path).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Accept", "application/json")
        return conn
    }

    private fun readResponse(conn: HttpURLConnection): Pair<Int, JSONObject?> {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        val json = try {
            if (text.isBlank()) null else JSONObject(text)
        } catch (_: Throwable) {
            null
        }
        return code to json
    }
}

object AccountManager {
    private const val PREFS = "server_account"
    private const val KEY_USERNAME = "username"
    private const val KEY_SESSION = "session_id"
    private const val KEY_DEVICE = "device_id"
    private const val KEY_SUSPEND_REASON = "suspend_reason"
    private const val KEY_HANDLED = "handled_command_ids"
    private const val KEY_REPORT_QUEUE = "call_report_queue"
    private const val POLL_INTERVAL_MS = 30_000L

    private val scope = CoroutineScope(Dispatchers.IO)
    private var appContext: Context? = null
    private var pollJob: Job? = null
    @Volatile private var syncing = false

    private val _state = MutableStateFlow<AccountState>(AccountState.LoggedOut())
    val state: StateFlow<AccountState> = _state.asStateFlow()

    private val _pendingMessage = MutableStateFlow<String?>(null)
    val pendingMessage: StateFlow<String?> = _pendingMessage.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val prefs = prefs() ?: return
        val username = prefs.getString(KEY_USERNAME, null)
        val session = prefs.getString(KEY_SESSION, null)
        _state.value = when {
            username.isNullOrBlank() || session.isNullOrBlank() -> AccountState.LoggedOut()
            prefs.contains(KEY_SUSPEND_REASON) ->
                AccountState.Suspended(username, prefs.getString(KEY_SUSPEND_REASON, null))
            else -> AccountState.Active(username, online = false)
        }
    }

    private fun prefs() = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun deviceId(): String {
        val prefs = prefs() ?: return "unknown"
        prefs.getString(KEY_DEVICE, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE, id).apply()
        return id
    }

    private fun username(): String? = prefs()?.getString(KEY_USERNAME, null)?.takeIf { it.isNotBlank() }
    private fun sessionId(): String? = prefs()?.getString(KEY_SESSION, null)?.takeIf { it.isNotBlank() }

    /** Throws ServerException with a user-readable message on failure. */
    suspend fun login(usernameInput: String, password: String) {
        val username = usernameInput.trim().lowercase()
        val result = ServerApi.login(username, password, deviceId())
        prefs()?.edit()
            ?.putString(KEY_USERNAME, username)
            ?.putString(KEY_SESSION, result.sessionId)
            ?.remove(KEY_SUSPEND_REASON)
            ?.apply()
        _state.value = AccountState.Active(username, online = true)
        scope.launch { syncNow() }
    }

    fun logout(message: String? = null) {
        prefs()?.edit()
            ?.remove(KEY_USERNAME)
            ?.remove(KEY_SESSION)
            ?.remove(KEY_SUSPEND_REASON)
            ?.apply()
        _pendingMessage.value = null
        _state.value = AccountState.LoggedOut(message)
    }

    fun dismissMessage() {
        _pendingMessage.value = null
    }

    /** Foreground polling: immediate sync, then every 30s. Idempotent. */
    fun startForeground() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                syncNow()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stopForeground() {
        pollJob?.cancel()
        pollJob = null
    }

    fun retrySync() {
        scope.launch { syncNow() }
    }

    /**
     * Validate session, heartbeat, fetch commands, flush call reports.
     * Network failure never locks the user out: an active session stays
     * usable offline and retries on the next poll.
     */
    suspend fun syncNow() {
        val username = username() ?: return
        val session = sessionId() ?: return
        if (syncing) return
        syncing = true
        try {
            val result = ServerApi.validate(username, session, deviceId())
            when {
                result.status == "SUSPENDED" -> {
                    val reason = prefs()?.getString(KEY_SUSPEND_REASON, null)
                    if (!prefs()!!.contains(KEY_SUSPEND_REASON)) {
                        prefs()?.edit()?.putString(KEY_SUSPEND_REASON, reason ?: "")?.apply()
                    }
                    _state.value = AccountState.Suspended(username, reason?.ifBlank { null })
                }
                !result.sessionValid || result.status == "REVOKED" -> {
                    logout("Your session has ended. Please log in again.")
                    return
                }
                else -> {
                    prefs()?.edit()?.remove(KEY_SUSPEND_REASON)?.apply()
                    _state.value = AccountState.Active(username, online = true)
                }
            }
            try {
                ServerApi.heartbeat(username, session)
            } catch (_: ServerException) {
            }
            val commands = ServerApi.pendingCommands(username)
            for (command in commands) handleCommand(command)
            flushReportQueue()
        } catch (e: ServerException) {
            if (e.kind == ServerErrorKind.NETWORK) {
                val current = _state.value
                if (current is AccountState.Active) {
                    _state.value = current.copy(online = false)
                }
            }
        } catch (_: Throwable) {
        } finally {
            syncing = false
        }
    }

    private fun handleCommand(command: ServerCommand) {
        // The server marks commands delivered on fetch, so dedupe locally:
        // a command id is handled exactly once, even across restarts.
        val prefs = prefs() ?: return
        val handled = prefs.getString(KEY_HANDLED, "").orEmpty()
            .split(',').filter { it.isNotBlank() }.toMutableList()
        if (command.id.isNotBlank()) {
            if (handled.contains(command.id)) return
            handled.add(command.id)
            prefs.edit()
                .putString(KEY_HANDLED, handled.takeLast(100).joinToString(","))
                .apply()
        }
        val username = username() ?: return
        when (command.type) {
            "SHOW_MESSAGE" -> _pendingMessage.value =
                command.payload.ifBlank { "Message from admin" }
            "LOGOUT_NOW" -> logout("You were logged out by the admin.")
            "SUSPEND_ACCOUNT" -> {
                prefs.edit().putString(KEY_SUSPEND_REASON, command.payload).apply()
                _state.value = AccountState.Suspended(username, command.payload.ifBlank { null })
            }
            "RESTORE_ACCOUNT" -> {
                prefs.edit().remove(KEY_SUSPEND_REASON).apply()
                _state.value = AccountState.Active(username, online = true)
            }
        }
    }

    /**
     * Queue a call report and try to send it. Never blocks call UI;
     * offline reports persist and flush on the next successful sync.
     */
    fun reportCall(callType: String, number: String, durationSecs: Int, simSlot: Int) {
        if (username() == null) return
        if (number.isBlank()) return
        try {
            val prefs = prefs() ?: return
            val queue = JSONArray(prefs.getString(KEY_REPORT_QUEUE, "[]"))
            queue.put(
                JSONObject()
                    .put("call_type", callType)
                    .put("number", number)
                    .put("duration", durationSecs.coerceAtLeast(0))
                    .put("sim_slot", simSlot.coerceAtLeast(1))
            )
            // Keep the queue bounded; oldest reports drop first.
            val trimmed = JSONArray()
            val start = maxOf(0, queue.length() - 100)
            for (i in start until queue.length()) trimmed.put(queue.get(i))
            prefs.edit().putString(KEY_REPORT_QUEUE, trimmed.toString()).apply()
        } catch (_: Throwable) {
            return
        }
        scope.launch { flushReportQueue() }
    }

    private suspend fun flushReportQueue() {
        val username = username() ?: return
        val prefs = prefs() ?: return
        val queue = try {
            JSONArray(prefs.getString(KEY_REPORT_QUEUE, "[]"))
        } catch (_: Throwable) {
            JSONArray()
        }
        if (queue.length() == 0) return
        val remaining = JSONArray()
        var stopped = false
        for (i in 0 until queue.length()) {
            val item = queue.optJSONObject(i) ?: continue
            if (stopped) {
                remaining.put(item)
                continue
            }
            try {
                ServerApi.reportCall(
                    username = username,
                    callType = item.optString("call_type", "GENUINE"),
                    number = item.optString("number"),
                    durationSecs = item.optInt("duration", 0),
                    simSlot = item.optInt("sim_slot", 1)
                )
            } catch (e: ServerException) {
                if (e.kind == ServerErrorKind.USER_NOT_FOUND) {
                    // Account gone on the server; the report can never land.
                    continue
                }
                stopped = true
                remaining.put(item)
            }
        }
        prefs.edit().putString(KEY_REPORT_QUEUE, remaining.toString()).apply()
    }
}
