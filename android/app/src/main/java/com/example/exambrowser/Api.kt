package com.example.exambrowser

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Hasil panggilan server. code = -1 kalau server tidak terjangkau. */
class ApiResult(val code: Int, val json: JSONObject?, val error: String?, val ms: Long) {
    val ok: Boolean get() = code in 200..299

    fun message(): String {
        val fromServer = json?.optString("error").orEmpty()
        return when {
            fromServer.isNotEmpty() -> fromServer
            error != null -> error
            else -> "Gagal ($code)"
        }
    }
}

/** Klien HTTP kecil. Semua callback dipanggil di main thread. */
object Api {
    var baseUrl: String = ""
    var sessionToken: String = ""

    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    fun normalize(raw: String): String {
        var s = raw.trim().trimEnd('/')
        if (s.isNotEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        return s
    }

    fun get(path: String, cb: (ApiResult) -> Unit) = request("GET", path, null, null, cb)

    fun postJson(path: String, body: JSONObject, cb: (ApiResult) -> Unit) =
        request("POST", path, body.toString().toByteArray(Charsets.UTF_8), "application/json", cb)

    fun postBytes(path: String, bytes: ByteArray, type: String, cb: (ApiResult) -> Unit) =
        request("POST", path, bytes, type, cb)

    private fun request(method: String, path: String, body: ByteArray?, type: String?, cb: (ApiResult) -> Unit) {
        // ambil nilai di thread pemanggil supaya tidak berubah sebelum request jalan
        val url = baseUrl + path
        val token = sessionToken
        pool.execute {
            val start = System.currentTimeMillis()
            val result = try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = method
                conn.connectTimeout = 8000
                conn.readTimeout = 10000
                if (token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $token")
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", type ?: "application/octet-stream")
                    conn.outputStream.use { it.write(body) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                conn.disconnect()
                val json = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    null
                }
                ApiResult(code, json, null, System.currentTimeMillis() - start)
            } catch (e: Exception) {
                ApiResult(-1, null, "Tidak bisa terhubung ke server", System.currentTimeMillis() - start)
            }
            main.post { cb(result) }
        }
    }
}
