package com.mtpali.notification

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.URI
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object MqttSettings {
    private const val ALIAS = "notification.mqtt.login.v1"
    private fun store(c: Context) = c.getSharedPreferences("mqtt_tls", Context.MODE_PRIVATE)
    fun address(c: Context) = store(c).getString("address", "").orEmpty()
    fun user(c: Context) = store(c).getString("user", "").orEmpty()
    fun revision(c: Context) = store(c).getString("revision", "").orEmpty()
    fun interval(c: Context) = store(c).getInt("interval", 180)
    fun enabled(c: Context) = Prefs.receiverTransport(c) == Prefs.RECEIVER_MQTT
    fun validKey(value: String) = value.matches(Regex("[a-f0-9]{32}"))
    fun newKey(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun endpoint(text: String): URI {
        val uri = URI("ssl://" + text.trim())
        require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.rawPath.isNullOrEmpty() &&
            uri.rawQuery == null && uri.rawFragment == null && !text.endsWith(':') &&
            (uri.port == -1 || uri.port in 1..65535))
        return URI("ssl", null, uri.host.lowercase(), if (uri.port == -1) 8883 else uri.port, null, null, null)
    }

    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    // A blank password can only reuse the same account on the same host and port.
    fun save(c: Context, server: String, login: String, pass: String, seconds: Int) {
        val address = endpoint(server).authority
        val old = store(c)
        require(login.isNotBlank() && login.toByteArray().size <= 512 && '\u0000' !in login)
        require(seconds in listOf(60, 180, 300))
        val edit = old.edit()
        if (pass.isEmpty()) {
            require(address == address(c) && login == user(c) && old.contains("secret"))
            if (interval(c) == seconds) return
        } else {
            require(pass.toByteArray().size <= 1024 && '\u0000' !in pass)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD("$address|$login".toByteArray())
            require(cipher.iv.size == 12)
            edit.putString("secret", Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(pass.toByteArray())))
        }
        edit.putString("address", address).putString("user", login).putInt("interval", seconds)
            .putString("revision", UUID.randomUUID().toString()).apply()
    }

    fun password(c: Context): String {
        val bytes = Base64.getDecoder().decode(store(c).getString("secret", "").orEmpty())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD("${address(c)}|${user(c)}".toByteArray())
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    fun session(c: Context) = Prefs.mode(c) + ":" + Prefs.pairCode(c) + ":" +
        Prefs.receiverTransport(c) + if (enabled(c)) ":" + revision(c) else ""

    // One session per role in a two-phone pair. The key itself is never sent to the broker.
    fun clientId(pair: String, sender: Boolean) =
        "nt" + NotificationReference.hash("mqtt-1:$sender:$pair").take(21)
}

internal object MqttBus {
    private class Binding(val session: String, val link: MqttLink)
    @Volatile private var current: Binding? = null
    fun bind(session: String, link: MqttLink) { current = Binding(session, link) }
    fun unbind(link: MqttLink) { if (current?.link === link) current = null }
    private fun active(c: Context): MqttLink? {
        val value = current ?: return null
        return value.link.takeIf { it.isReady && value.session == MqttSettings.session(c) &&
            (Prefs.mode(c) == Prefs.MODE_SENDER || Prefs.receiverEnabled(c)) }
    }
    fun ready(c: Context) = active(c) != null
    fun send(c: Context, m: OutboxMessage): Boolean {
        val link = active(c) ?: return false
        val pair = Prefs.pairCode(c)
        val sender = Prefs.mode(c) == Prefs.MODE_SENDER
        if (m.mode != Prefs.mode(c) || m.kind != (if (sender) "mirror" else "command") ||
            m.topic != (if (sender) CryptoBox.topic(pair) else CryptoBox.commandTopic(pair)) ||
            m.relayUrl != Prefs.destination(c) || m.expiresAt <= System.currentTimeMillis()) return false
        return link.publish(m.topic, m.payload)
    }
}
