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
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import java.util.concurrent.Executors

/**
 * Uploads the current diagnostic journal to the repository's root лог.txt.
 * The fine-grained GitHub token is encrypted with an Android Keystore key and
 * is never embedded in the APK or written to the diagnostic journal.
 */
object GitHubLogUploader {
    private const val REPO = "FFePPi1/BackpackBrawl-AI"
    private const val FILE_PATH = "%D0%BB%D0%BE%D0%B3.txt"
    private const val KEY_ALIAS = "backpack_brawl_github_token_v1"
    private const val PREFS = "github_log_auth"
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun uploadOrConfigure(context: Context, rawLog: String) {
        val crashFile = java.io.File(context.applicationContext.filesDir, "last_crash.txt")
        val crashReport = try { if (crashFile.exists()) crashFile.readText(Charsets.UTF_8) else "" } catch (_: Exception) { "" }
        val combined = buildString {
            if (rawLog.isNotBlank()) append(rawLog)
            if (crashReport.isNotBlank()) {
                append("\\n\\n===== ПОСЛЕДНИЙ АВАРИЙНЫЙ ОТЧЁТ =====\\n")
                append(crashReport)
            }
        }
        val log = sanitize(combined).takeLast(250_000)
        if (log.isBlank()) {
            Toast.makeText(context, "Журнал пуст — сначала запусти автоигру", Toast.LENGTH_LONG).show()
            return
        }
        val token = readToken(context)
        if (token.isNullOrBlank()) {
            showTokenDialog(context, log)
        } else {
            Toast.makeText(context, "Отправляю лог в GitHub…", Toast.LENGTH_SHORT).show()
            upload(context.applicationContext, token, log)
        }
    }

    private fun showTokenDialog(context: Context, log: String) {
        val input = EditText(context).apply {
            hint = "github_pat_…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        AlertDialog.Builder(context)
            .setTitle("Подключить GitHub один раз")
            .setMessage(
                "Создай Fine-grained personal access token на GitHub только для репозитория $REPO. " +
                "Выдай разрешение Contents: Read and write. Вставь токен сюда — он будет зашифрован Android и сохранён на этом телефоне. " +
                "В APK и в лог он не попадёт."
            )
            .setView(input)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить и отправить") { _, _ ->
                val value = input.text.toString().trim()
                if (!(value.startsWith("github_pat_") || value.startsWith("ghp_")) || value.length < 30) {
                    Toast.makeText(context, "Похоже, это не GitHub token. Проверь и повтори.", Toast.LENGTH_LONG).show()
                } else {
                    try {
                        saveToken(context, value)
                        Toast.makeText(context, "Токен зашифрован. Отправляю лог…", Toast.LENGTH_SHORT).show()
                        upload(context.applicationContext, value, log)
                    } catch (e: Exception) {
                        Toast.makeText(context, "Не удалось безопасно сохранить токен: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun upload(context: Context, token: String, log: String) {
        executor.execute {
            try {
                val api = "https://api.github.com/repos/$REPO/contents/$FILE_PATH"
                val current = request("GET", "$api?ref=main", token, null)
                val sha = if (current.first == 200) JSONObject(current.second).optString("sha").takeIf { it.isNotBlank() }
                          else if (current.first == 404) null
                          else throw IllegalStateException("GitHub GET HTTP ${current.first}: ${errorMessage(current.second)}")
                val payload = JSONObject()
                    .put("message", "Update diagnostic log from Android bot")
                    .put("content", Base64.encodeToString(log.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                    .put("branch", "main")
                if (sha != null) payload.put("sha", sha)
                val result = request("PUT", api, token, payload.toString())
                if (result.first !in 200..201) {
                    if (result.first == 401 || result.first == 403) clearToken(context)
                    throw IllegalStateException("GitHub PUT HTTP ${result.first}: ${errorMessage(result.second)}")
                }
                try { java.io.File(context.filesDir, "last_crash.txt").delete() } catch (_: Exception) {}
                main.post {
                    Toast.makeText(context, "Лог и аварийный отчёт отправлены в GitHub: $REPO/лог.txt", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                main.post {
                    Toast.makeText(context, "Не удалось отправить лог: ${e.message ?: "ошибка сети"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun request(method: String, url: String, token: String, body: String?): Pair<Int, String> {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "BackpackBrawlAI-Android")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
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

    private fun sanitize(value: String): String = value
        .replace(Regex("(?i)(gh[pousr]_[A-Za-z0-9_]{20,})"), "[TOKEN REDACTED]")
        .replace(Regex("(?i)(github_pat_[A-Za-z0-9_]{20,})"), "[TOKEN REDACTED]")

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
