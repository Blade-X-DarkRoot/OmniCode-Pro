package com.omnicode.ai.runtime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Backup & restore of the whole OmniRoute setup, so reconnecting providers
 * is a one-time job even after reinstalling/rebuilding the app.
 *
 * What is inside the backup file:
 *  - omniroute/   the gateway data dir (~/.omniroute inside Ubuntu):
 *                 storage.sqlite (provider connections, combos, API keys,
 *                 settings) and .env (STORAGE_ENCRYPTION_KEY, without which
 *                 the stored credentials cannot be decrypted).
 *                 Logs and call archives are skipped to keep it small.
 *  - opencode/opencode.json   the synced OpenCode config, if present.
 *  - manifest.json            app settings (model, endpoint, route toggle)
 *                 and the API key from SecureStore.
 *
 * The file is a plain zip, or AES-GCM encrypted (magic "OMCBK1") when the
 * user sets a password. Either way it contains API keys, so the UI warns
 * the user to keep it private.
 */
object BackupManager {

    data class Result(val ok: Boolean, val message: String)

    private const val MAGIC = "OMCBK1"
    private val SKIP_DIRS = setOf("call_logs", "logs", "backups")

    private fun rootfsDir(context: Context) =
        File(context.filesDir, "omnicode_env/ubuntu-rootfs")

    private fun omniDataDir(context: Context) =
        File(rootfsDir(context), "root/.omniroute")

    private fun openCodeConfig(context: Context) =
        File(rootfsDir(context), "root/.config/opencode/opencode.json")

    suspend fun export(
        context: Context,
        runtime: LinuxRuntimeManager,
        out: OutputStream,
        password: String
    ): Result = withContext(Dispatchers.IO) {
        val dataDir = omniDataDir(context)
        if (!File(dataDir, "storage.sqlite").exists()) {
            return@withContext Result(
                false,
                "OmniRoute-এর ডেটা পাওয়া যায়নি। আগে OmniRoute চালু করে provider connect করো, তারপর ব্যাকআপ নাও।"
            )
        }
        // Stop the gateway first so SQLite flushes its WAL into the main
        // file; copying a live database can produce a corrupt backup.
        val wasRunning = runtime.isOmniRouteRunning.value
        if (wasRunning && !runtime.stopOmniRouteAndWait()) {
            return@withContext Result(
                false,
                "OmniRoute বন্ধ করা যাচ্ছে না, তাই ব্যাকআপ নেওয়া হয়নি। অ্যাপটা বন্ধ করে আবার খুলে চেষ্টা করো।"
            )
        }
        try {
            val counts = countProvidersCombos(File(dataDir, "storage.sqlite"))
            val prefs = context.getSharedPreferences("omnicode_keys", Context.MODE_PRIVATE)
            val manifest = JSONObject().apply {
                put("format", 1)
                put("createdAt", System.currentTimeMillis())
                put("useOmniRoute", prefs.getBoolean("use_omniroute", true))
                put("customEndpoint", prefs.getString("custom_endpoint", "") ?: "")
                put("model", prefs.getString("model", "auto/best-coding") ?: "auto/best-coding")
                put("apiKey", SecureStore.getApiKey(context))
                put("providerCount", counts.first)
                put("comboCount", counts.second)
            }
            val zipBytes = ByteArrayOutputStream().also { baos ->
                ZipOutputStream(baos).use { zip ->
                    zip.putNextEntry(ZipEntry("manifest.json"))
                    zip.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    addDirToZip(zip, dataDir, "omniroute")
                    val cfg = openCodeConfig(context)
                    if (cfg.exists()) {
                        zip.putNextEntry(ZipEntry("opencode/opencode.json"))
                        cfg.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }.toByteArray()
            val payload = if (password.isEmpty()) zipBytes else encrypt(zipBytes, password)
            out.use { it.write(payload) }
            Result(
                true,
                "ব্যাকআপ তৈরি হয়েছে (${payload.size / 1024} KB) — ${counts.first}টি provider connection আর ${counts.second}টি combo সেভ হয়েছে। ফাইলটা নিরাপদ জায়গায় রাখো—এর ভেতরে তোমার API key আছে।"
            )
        } catch (e: Exception) {
            Result(false, "ব্যাকআপ তৈরি করা যায়নি: ${e.message}")
        } finally {
            if (wasRunning) runtime.startOmniRoute()
        }
    }

    suspend fun import(
        context: Context,
        runtime: LinuxRuntimeManager,
        input: InputStream,
        password: String
    ): Result = withContext(Dispatchers.IO) {
        val raw = try {
            input.use { it.readBytes() }
        } catch (e: Exception) {
            return@withContext Result(false, "ফাইলটা পড়া যায়নি: ${e.message}")
        }
        val magicBytes = MAGIC.toByteArray(Charsets.UTF_8)
        val isEncrypted = raw.size > magicBytes.size &&
            magicBytes.indices.all { raw[it] == magicBytes[it] }
        val zipBytes = if (isEncrypted) {
            if (password.isEmpty()) {
                return@withContext Result(false, "এই ব্যাকআপটা পাসওয়ার্ড দিয়ে এনক্রিপ্ট করা। পাসওয়ার্ড দিয়ে আবার চেষ্টা করো।")
            }
            decrypt(raw, password)
                ?: return@withContext Result(false, "পাসওয়ার্ড ভুল, অথবা ফাইলটা নষ্ট।")
        } else raw

        val tmpDir = File(context.cacheDir, "backup_restore_tmp")
        try {
            tmpDir.deleteRecursively()
            tmpDir.mkdirs()
            unzipSafely(zipBytes, tmpDir)
            val manifestFile = File(tmpDir, "manifest.json")
            val restoredData = File(tmpDir, "omniroute")
            if (!manifestFile.exists() || !File(restoredData, "storage.sqlite").exists()) {
                return@withContext Result(false, "এটা OmniCode-এর ব্যাকআপ ফাইল মনে হচ্ছে না।")
            }
            val manifest = JSONObject(manifestFile.readText())
            val hasEnv = File(restoredData, ".env").exists()
            val counts = countProvidersCombos(File(restoredData, "storage.sqlite"))
            if (counts.first == 0 && counts.second == 0) {
                return@withContext Result(
                    false,
                    "এই ব্যাকআপ ফাইলে কোনো provider বা combo নেই—সম্ভবত ব্যাকআপটা খালি সেটআপ থেকে নেওয়া হয়েছিল। আগের সেটআপ থাকা অবস্থায় নতুন করে ব্যাকআপ নাও।"
                )
            }

            // Replace the live data dir only once the gateway is really
            // stopped; a surviving gateway process would overwrite the
            // restored database with its in-memory/empty state.
            if (!runtime.stopOmniRouteAndWait()) {
                return@withContext Result(
                    false,
                    "OmniRoute বন্ধ করা যাচ্ছে না, তাই রিস্টোর করা হয়নি। অ্যাপটা পুরোপুরি বন্ধ করে আবার খুলে রিস্টোর করো।"
                )
            }
            val dataDir = omniDataDir(context)
            dataDir.deleteRecursively()
            copyDir(restoredData, dataDir)

            val restoredCfg = File(tmpDir, "opencode/opencode.json")
            if (restoredCfg.exists()) {
                val cfg = openCodeConfig(context)
                cfg.parentFile?.mkdirs()
                restoredCfg.copyTo(cfg, overwrite = true)
            }

            context.getSharedPreferences("omnicode_keys", Context.MODE_PRIVATE).edit()
                .putBoolean("use_omniroute", manifest.optBoolean("useOmniRoute", true))
                .putString("custom_endpoint", manifest.optString("customEndpoint", ""))
                .putString("model", manifest.optString("model", "auto/best-coding"))
                .apply()
            SecureStore.setApiKey(context, manifest.optString("apiKey", ""))
            runtime.syncOpenCodeConfig()
            runtime.startOmniRoute()

            Result(
                true,
                if (hasEnv) "রিস্টোর হয়ে গেছে! Provider, combo আর API key আগের মতো ফিরে এসেছে, OmniRoute চালু করা হয়েছে।"
                else "রিস্টোর হয়েছে, তবে ব্যাকআপে .env ছিল না—কিছু provider key নাও কাজ করতে পারে।"
            )
        } catch (e: Exception) {
            Result(false, "রিস্টোর করা যায়নি: ${e.message}")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /** Counts provider-connection and combo rows in the OmniRoute DB. */
    private fun countProvidersCombos(dbFile: File): Pair<Int, Int> {
        return try {
            val db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY
            )
            db.use {
                val tables = mutableListOf<String>()
                it.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table'", null
                ).use { c -> while (c.moveToNext()) tables.add(c.getString(0)) }
                fun countLike(vararg needles: String): Int {
                    var total = 0
                    for (t in tables) {
                        if (needles.any { n -> t.lowercase().contains(n) }) {
                            it.rawQuery("SELECT COUNT(*) FROM \"$t\"", null).use { c ->
                                if (c.moveToFirst()) total += c.getInt(0)
                            }
                        }
                    }
                    return total
                }
                countLike("provider", "connection", "account") to countLike("combo")
            }
        } catch (e: Exception) {
            -1 to -1
        }
    }

    private fun addDirToZip(zip: ZipOutputStream, dir: File, prefix: String) {
        dir.listFiles()?.sortedBy { it.name }?.forEach { file ->
            if (file.isDirectory) {
                if (file.name !in SKIP_DIRS) addDirToZip(zip, file, "$prefix/${file.name}")
            } else {
                zip.putNextEntry(ZipEntry("$prefix/${file.name}"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun unzipSafely(zipBytes: ByteArray, destDir: File) {
        val destCanonical = destDir.canonicalPath
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val target = File(destDir, entry.name)
                require(target.canonicalPath.startsWith(destCanonical)) {
                    "Invalid backup entry: ${entry.name}"
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    target.outputStream().use { zip.copyTo(it) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun copyDir(from: File, to: File) {
        to.mkdirs()
        from.listFiles()?.forEach { file ->
            val target = File(to, file.name)
            if (file.isDirectory) copyDir(file, target)
            else file.copyTo(target, overwrite = true)
        }
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return SecretKeySpec(key, "AES")
    }

    private fun encrypt(plain: ByteArray, password: String): ByteArray {
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
        return MAGIC.toByteArray(Charsets.UTF_8) + salt + iv + cipher.doFinal(plain)
    }

    private fun decrypt(raw: ByteArray, password: String): ByteArray? = try {
        val offset = MAGIC.length
        val salt = raw.copyOfRange(offset, offset + 16)
        val iv = raw.copyOfRange(offset + 16, offset + 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
        cipher.doFinal(raw.copyOfRange(offset + 28, raw.size))
    } catch (e: Exception) {
        null
    }
}
