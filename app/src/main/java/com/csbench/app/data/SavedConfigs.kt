package com.csbench.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 已保存配置的可见元数据；订阅正文只以密文落盘。 */
data class SavedConfig(
    val id: String,
    val name: String,
    val savedAtMs: Long,
    val nodeCount: Int,
    val sizeBytes: Int,
)

/**
 * 已保存配置仓库：订阅正文经 Android Keystore 的 AES-GCM 密钥加密后
 * 存入应用私有目录（manifest 已设 allowBackup=false，不随系统备份上传）。
 * 密钥不出 Keystore；索引文件只含名称、时间与数量，不含地址或凭据。
 */
class SavedConfigStore(context: Context) {

    private val dir = File(context.filesDir, "saved-configs").apply { mkdirs() }
    private val indexFile = File(dir, "index.json")

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain) // GCM IV 固定 12 字节，密文含 16 字节校验尾
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, IV_LEN))
        return c.doFinal(blob, IV_LEN, blob.size - IV_LEN)
    }

    suspend fun list(): List<SavedConfig> = withContext(Dispatchers.IO) { listSync() }

    /** 保存（同内容覆盖旧条目）。失败抛出，由调用方提示但不影响导入结果。 */
    suspend fun save(content: String, name: String, nodeCount: Int): SavedConfig =
        withContext(Dispatchers.IO) {
            val bytes = content.toByteArray(Charsets.UTF_8)
            val id = idOf(content)
            File(dir, "$id.bin").writeBytes(encrypt(bytes))
            val entry = SavedConfig(id, name, System.currentTimeMillis(), nodeCount, bytes.size)
            writeIndex(listSync().filter { it.id != id } + entry)
            entry
        }

    suspend fun load(id: String): String? = withContext(Dispatchers.IO) {
        val f = File(dir, "$id.bin")
        if (!f.exists()) return@withContext null
        runCatching { decrypt(f.readBytes()).toString(Charsets.UTF_8) }.getOrNull()
    }

    suspend fun delete(id: String): List<SavedConfig> = withContext(Dispatchers.IO) {
        File(dir, "$id.bin").delete()
        val rest = listSync().filter { it.id != id }
        writeIndex(rest)
        rest
    }

    private fun listSync(): List<SavedConfig> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText())
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                SavedConfig(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    savedAtMs = o.getLong("savedAtMs"),
                    nodeCount = o.getInt("nodeCount"),
                    sizeBytes = o.getInt("sizeBytes"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeIndex(items: List<SavedConfig>) {
        val arr = JSONArray()
        items.sortedByDescending { it.savedAtMs }.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("savedAtMs", it.savedAtMs)
                    .put("nodeCount", it.nodeCount)
                    .put("sizeBytes", it.sizeBytes)
            )
        }
        indexFile.writeText(arr.toString())
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "csbench_saved_configs"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_LEN = 12

        /** 以订阅明文的 SHA-256 前缀作为身份，同内容自动去重。 */
        fun idOf(content: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(content.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(32)
    }
}
