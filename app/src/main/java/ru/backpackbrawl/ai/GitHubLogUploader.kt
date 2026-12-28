package ru.backpackbrawl.ai

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.widget.EditText
import android.widget.Toast
import android.text.InputType
import org.json.JSONObject
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Streams the diagnostic journal directly to the repository Contents API.
 * The fine-grained GitHub token is encrypted by Android Keystore and is never
 * embedded in the APK or written to the diagnostic journal.
 */
object GitHubLogUploader {
    private const val REPO = "FFePPi1/BackpackBrawl-AI"
    private const val FILE_PATH = "%D0%BB%D0%BE%D0%B3.txt"
    private const val KEY_ALIAS = "backpack_brawl_github_token_v1"
    private const val PREFS = "github_log_auth"
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun uploadOrConfigure(context: Context) {
        if (AiDiagnosticLog.fileSize() <= 0L) {
            Toast.makeText(context, "Журнал пуст", Toast.LENGTH_LONG).show()
            return
        }
        val token = readToken(context)
        if (token.isNullOrBlank()) showTokenDialog(context)
        else {
            Toast.makeText(context, "Отправляю весь журнал в GitHub…", Toast.LENGTH_SHORT).show()
            upload(context.applicationContext, token)
        }
    }

    private fun showTokenDialog(context: Context) {
        val input = EditText(context).apply {
            hint = "github_pat_…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        AlertDialog.Builder(context)
            .setTitle("Подключить GitHub один раз")
            .setMessage(
                "Нужен Fine-grained token только для репозитория $REPO. " +
                "В настройках токена выбери Only select repositories → $REPO и Contents: Read and write. " +
                "Создай его на github.com/settings/personal-access-tokens/new и вставь сюда. " +
                "Токен будет зашифрован Android Keystore и сохранён только на этом телефоне; в APK и журнал он не попадёт."
            )
            .setView(input)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить и отправить") { _, _ ->
                val value = input.text.toString().trim()
                if (!value.startsWith("github_pat_") || value.length < 30) {
                    Toast.makeText(context, "Нужен Fine-grained token формата github_pat_…", Toast.LENGTH_LONG).show()
                } else {
                    try {
                        saveToken(context, value)
                        Toast.makeText(context, "Токен зашифрован. Отправляю журнал…", Toast.LENGTH_SHORT).show()
                        upload(context.applicationContext, value)
                    } catch (e: Exception) {
                        Toast.makeText(context, "Не удалось безопасно сохранить токен: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun upload(context: Context, token: String) {
        executor.execute {
            try {
                val api = "https://api.github.com/repos/$REPO/contents/$FILE_PATH"
                val current = request("GET", "$api?ref=main", token)
                val sha = if (current.first == 200) JSONObject(current.second).optString("sha").takeIf { it.isNotBlank() }
                          else if (current.first == 404) null
                          else throw IllegalStateException("GitHub GET HTTP ${current.first}: ${errorMessage(current.second)}")

                val payloadHeader = JSONObject()
                    .put("message", "Update diagnostic log from Android bot")
                    .put("branch", "main")
                if (sha != null) payloadHeader.put("sha", sha)
                val prefix = payloadHeader.toString().dropLast(1) + ",\"content\":\""

                val connection = (URL(api).openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 20_000
                    readTimeout = 90_000
                    doOutput = true
                    setChunkedStreamingMode(64 * 1024)
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                    setRequestProperty("User-Agent", "BackpackBrawlAI-Android")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val result: Pair<Int, String>
                try {
                    connection.outputStream.use { output ->
                        output.write(prefix.toByteArray(Charsets.UTF_8))
                        // Closing the Base64 encoder finalizes padding without closing
                        // the HTTP stream; the JSON suffix is written immediately after it.
                        val nonClosing = object : FilterOutputStream(output) {
                            override fun close() { flush() }
                        }
                        val encoded = java.util.Base64.getEncoder().wrap(nonClosing)
                        val copied = AiDiagnosticLog.copyTo(encoded)
                        encoded.close()
                        output.write("\"}".toByteArray(Charsets.UTF_8))
                        output.flush()
                        if (copied <= 0L) throw IllegalStateException("Журнал пуст")
                    }
                    val code = connection.responseCode
                    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                    val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    result = code to response
                } finally {
                    connection.disconnect()
                }
                if (result.first !in 200..201) {
                    if (result.first == 401 || result.first == 403) clearToken(context)
                    throw IllegalStateException("GitHub PUT HTTP ${result.first}: ${errorMessage(result.second)}")
                }
                main.post {
                    Toast.makeText(context, "Весь журнал отправлен в GitHub: github.com/$REPO/blob/main/лог.txt", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                main.post {
                    Toast.makeText(context, "Не удалось отправить журнал: ${e.message ?: "ошибка сети"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun request(method: String, url: String, token: String): Pair<Int, String> {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "BackpackBrawlAI-Android")
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return code to response
        } finally {
            connection.disconnect()
        }
    }

    private fun errorMessage(body: String): String =
        try { JSONObject(body).optString("message").take(180) } catch (_: Exception) { body.take(180) }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun secretKey(): SecretKey {
        val store = keyStore()
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun saveToken(context: Context, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("token", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    private fun readToken(context: Context): String? {
        return try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val iv = prefs.getString("iv", null) ?: return null
            val encrypted = prefs.getString("token", null) ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), javax.crypto.spec.GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            clearToken(context)
            null
        }
    }

    private fun clearToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
