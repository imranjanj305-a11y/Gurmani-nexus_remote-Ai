
package com.germani.nexus

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class Store(context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "nexus_secure",
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var serverUrl: String
        get() = prefs.getString("url", "") ?: ""
        set(value) = prefs.edit()
            .putString("url", value.trim().trimEnd('/'))
            .apply()

    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(value) = prefs.edit().putString("token", value).apply()

    fun clear() = prefs.edit().clear().apply()
}

data class Status(
    val battery: Int?,
    val totalMb: Long,
    val freeMb: Long
)

data class RemoteCommand(
    val id: Int,
    val command: String
)

object DeviceInfo {

    fun model(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}"

    fun status(context: Context): Status {
        val intent: Intent? = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )

        val level = intent?.getIntExtra(
            BatteryManager.EXTRA_LEVEL,
            -1
        ) ?: -1

        val scale = intent?.getIntExtra(
            BatteryManager.EXTRA_SCALE,
            -1
        ) ?: -1

        val percentage =
            if (level >= 0 && scale > 0) {
                level * 100 / scale
            } else {
                null
            }

        val stats = StatFs(
            Environment.getDataDirectory().path
        )

        return Status(
            percentage,
            stats.totalBytes / 1_048_576,
            stats.availableBytes / 1_048_576
        )
    }
}

object Api {

    private fun call(
        url: String,
        method: String,
        body: JSONObject? = null,
        bearer: String? = null
    ): Pair<Int, String> {

        val connection =
            URL(url).openConnection() as HttpURLConnection

        try {
            connection.requestMethod = method
            connection.connectTimeout = 10000
            connection.readTimeout = 10000

            connection.setRequestProperty(
                "Accept",
                "application/json"
            )

            if (bearer != null) {
                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $bearer"
                )
            }

            if (body != null) {
                connection.doOutput = true

                connection.setRequestProperty(
                    "Content-Type",
                    "application/json"
                )

                connection.outputStream.use {
                    it.write(body.toString().toByteArray())
                }
            }

            val code = connection.responseCode

            val stream =
                if (code in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }

            val response = stream
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: ""

            return code to response

        } finally {
            connection.disconnect()
        }
    }

    suspend fun pair(
        server: String,
        code: String,
        name: String
    ): Result<String> = withContext(Dispatchers.IO) {

        runCatching {
            require(server.startsWith("https://")) {
                "Server URL must start with https://"
            }

            val body = JSONObject()
                .put("code", code.trim().uppercase())
                .put("name", name)
                .put("platform", "android")
                .put("model", DeviceInfo.model())

            val (status, response) = call(
                "$server/pairing/pair",
                "POST",
                body
            )

            if (status != 201) {
                error("Pairing failed ($status): $response")
            }

            JSONObject(response).getString("device_token")
        }
    }

    suspend fun heartbeat(
        server: String,
        token: String,
        statusInfo: Status
    ): Result<Unit> = withContext(Dispatchers.IO) {

        runCatching {
            val body = JSONObject()
                .put(
                    "battery_percent",
                    statusInfo.battery ?: JSONObject.NULL
                )
                .put("storage_total_mb", statusInfo.totalMb)
                .put("storage_free_mb", statusInfo.freeMb)

            val (status, response) = call(
                "$server/devices/me/heartbeat",
                "POST",
                body,
                token
            )

            if (status != 200) {
                error("Heartbeat failed ($status): $response")
            }
        }
    }

    suspend fun getCommands(
        server: String,
        token: String
    ): Result<List<RemoteCommand>> =
        withContext(Dispatchers.IO) {

            runCatching {
                val (status, response) = call(
                    "$server/devices/me/commands",
                    "GET",
                    bearer = token
                )

                if (status != 200) {
                    error("Command request failed ($status): $response")
                }

                val array = JSONArray(response)
                val commands = mutableListOf<RemoteCommand>()

                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)

                    commands.add(
                        RemoteCommand(
                            id = item.getInt("id"),
                            command = item.getString("command")
                        )
                    )
                }

                commands
            }
        }

    suspend fun reportCommand(
        server: String,
        token: String,
        commandId: Int,
        success: Boolean,
        detail: String
    ): Result<Unit> = withContext(Dispatchers.IO) {

        runCatching {
            val body = JSONObject()
                .put(
                    "status",
                    if (success) "completed" else "failed"
                )
                .put("detail", detail.take(240))

            val (status, response) = call(
                "$server/devices/me/commands/$commandId/result",
                "POST",
                body,
                token
            )

            if (status != 200) {
                error("Command result failed ($status): $response")
            }
        }
    }
}
