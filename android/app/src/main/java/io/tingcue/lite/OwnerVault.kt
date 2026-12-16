// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun Library.createOwnerTables() {
    exec(
        """CREATE TABLE IF NOT EXISTS owner_template(
      id INTEGER PRIMARY KEY CHECK(id=1),alias TEXT NOT NULL, model TEXT NOT NULL,
      pipeline TEXT NOT NULL,dim INTEGER NOT NULL, nonce TEXT NOT NULL, ciphertext TEXT NOT NULL,
      verified INTEGER NOT NULL,enabled INTEGER NOT NULL)"""
    )
}

internal class OwnerVault(
    private val store: Library,
    private val prefix: String = "tingcue.owner.",
) {
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private fun bytes(text: String) = Base64.decode(text, Base64.NO_WRAP)

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun cipher(
        mode: Int,
        key: SecretKey,
        alias: String,
        hash: String,
        dim: Int,
        iv: ByteArray? = null,
    ) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(mode, key) else init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(listOf(alias, hash, OwnerPolicy.version, dim).joinToString("/").toByteArray())
        }

    fun status() =
        store
            .readRows("SELECT verified,enabled FROM owner_template") {
                obj("verified" to it.getLong(0), "enabled" to (it.getLong(1) == 1L))
            }
            .firstOrNull() ?: obj("verified" to 0, "enabled" to false)

    @Synchronized
    fun clean() {
        val current =
            store.readRows("SELECT alias FROM owner_template") { it.getText(0) }.firstOrNull()
        keys
            .aliases()
            .toList()
            .filter { it.startsWith(prefix) && it != current }
            .forEach { keys.deleteEntry(it) }
    }

    @Synchronized
    fun write(hash: String, vector: FloatArray, commit: () -> Boolean = { true }) {
        val alias = prefix + UUID.randomUUID().toString()
        require(vector.size in 1..4096 && vector.all { it.isFinite() })
        val data = ByteBuffer.allocate(vector.size * 4)
        data.asFloatBuffer().put(vector)
        try {
            val gen = KeyGenerator.getInstance("AES", "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            val key = gen.generateKey()
            val encrypted = cipher(Cipher.ENCRYPT_MODE, key, alias, hash, vector.size)
            val blob = encrypted.doFinal(data.array())
            val loaded = keys.getKey(alias, null) as SecretKey
            val checkBytes =
                cipher(Cipher.DECRYPT_MODE, loaded, alias, hash, vector.size, encrypted.iv)
                    .doFinal(blob)
            try {
                check(checkBytes.contentEquals(data.array()))
            } finally {
                checkBytes.fill(0)
            }
            synchronized(store) {
                store.transaction {
                    check(commit()) { "CANCELLED" }
                    store.exec(
                        "INSERT OR REPLACE INTO owner_template VALUES(1,?,?,?,?,?,?,?,1)",
                        alias,
                        hash,
                        OwnerPolicy.version,
                        vector.size.toString(),
                        encode(encrypted.iv),
                        encode(blob),
                        System.currentTimeMillis().toString(),
                    )
                }
            }
        } finally {
            data.array().fill(0)
            clean()
        }
    }

    @Synchronized
    fun read(hash: String): FloatArray? {
        val row =
            store
                .readRows(
                    "SELECT alias,model,pipeline,dim,nonce,ciphertext FROM owner_template WHERE enabled=1"
                ) { s ->
                    List(6) { i -> s.getText(i) }
                }
                .firstOrNull() ?: return null
        val dim = row[3].toInt()
        check(
            row[0].startsWith(prefix) &&
                row[1] == hash &&
                row[2] == OwnerPolicy.version &&
                dim in 1..4096
        ) {
            "MISMATCH"
        }
        val key = keys.getKey(row[0], null) as SecretKey
        val plain =
            cipher(Cipher.DECRYPT_MODE, key, row[0], hash, dim, bytes(row[4]))
                .doFinal(bytes(row[5]))
        return try {
            check(plain.size == dim * 4)
            FloatArray(dim).also { ByteBuffer.wrap(plain).asFloatBuffer().get(it) }
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun enable(value: Boolean) =
        synchronized(store) {
            store.exec("UPDATE owner_template SET enabled=?", if (value) "1" else "0")
        }

    @Synchronized
    fun delete() {
        synchronized(store) { store.exec("DELETE FROM owner_template") }
        clean()
    }
}
