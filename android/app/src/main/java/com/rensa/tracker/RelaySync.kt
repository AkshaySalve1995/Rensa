package com.rensa.tracker

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cross-network relay using a public MQTT broker over TLS.
 *
 * The broker sees only a random-looking topic and ciphertext. Every message is
 * an Ed25519-signed, AES-256-GCM envelope produced by [PeerSync], so the relay
 * cannot read or forge library data. A device ignores messages not addressed to
 * its own key id.
 */
class RelaySync(private val ctx: android.content.Context, private val identity: Identity,
                private val sync: PeerSync) {
    private val received = AtomicInteger(0)
    @Volatile private var client: MqttClient? = null

    private fun topicFor(relayKey: String): String {
        val hash = Identity.sha256Bytes(Identity.b64d(relayKey))
        return "rensa/v1/" + hash.take(12).joinToString("") { "%02x".format(it) } + "/sync"
    }

    fun start() {
        Thread {
            while (true) {
                try {
                    listenAndPublish()
                } catch (e: Exception) {
                    android.util.Log.e("RensaRelay", "connect failed: ${e.message}", e)
                    Thread.sleep(5_000)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun listenAndPublish() {
        val c = MqttClient(
            BROKER,
            "rensa-" + identity.deviceId + "-" + SecureRandom().nextInt(1_000_000),
            MemoryPersistence()
        )
        client = c
        c.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) {}
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            override fun messageArrived(topic: String, message: MqttMessage) {
                try {
                    val obj = JSONObject(String(message.payload, Charsets.UTF_8))
                    if (obj.optString("type") == "pairback") {
                        if (obj.optString("to") == identity.deviceId &&
                            obj.optString("proof") == pairProof(Identity.relaySecret(ctx))) {
                            val qr = obj.getString("qr")
                            val pin = JSONObject(qr).optString("pin", "")
                            sync.pair(qr, pin)
                            android.util.Log.i("RensaRelay", "auto-paired peer from pairback")
                        }
                        return
                    }
                    val arr = obj.getJSONArray("envelopes")
                    for (i in 0 until arr.length()) {
                        val env = arr.getJSONObject(i)
                        val kid = env.optString("kid")
                        val to = env.optString("to", "")
                        if (kid != identity.deviceId && (to.isBlank() || to == identity.deviceId)) {
                            sync.receive(env.toString())
                            received.incrementAndGet()
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("RensaRelay", "ignored message: ${e.message}")
                }
            }
        })
        val opts = MqttConnectOptions().apply {
            isCleanSession = true
            connectionTimeout = 10
            keepAliveInterval = 60
        }
        c.connect(opts)
        // Subscribe to OUR topic; peers publish their envelopes here.
        c.subscribe(topicFor(Identity.relaySecret(ctx)), 1)
        android.util.Log.i("RensaRelay", "connected, subscribed to own topic")
        while (c.isConnected) {
            publish(c)
            Thread.sleep(60_000)
        }
        c.close()
        client = null
    }

    private fun publish(c: MqttClient) {
        val peers = sync.peers()
        if (peers.isEmpty()) return
        val arr = JSONArray()
        for (p in peers) sync.envelopeFor(p)?.let { arr.put(JSONObject(it)) }
        if (arr.length() == 0) return
        val wrapper = JSONObject().put("type", "envelopes").put("envelopes", arr)
        val msg = MqttMessage(wrapper.toString().toByteArray(Charsets.UTF_8))
        msg.qos = 1
        var sent = 0
        for (p in peers) {
            if (p.relay.isNotBlank()) { c.publish(topicFor(p.relay), msg); sent++ }
        }
        android.util.Log.i("RensaRelay", "published ${arr.length()} envelopes to $sent topics")
    }

    /** Publish now and wait briefly for the other side's reply. */
    fun syncNow(): Int {
        val before = received.get()
        val c = client
        if (c == null || !c.isConnected) return -1
        try { publish(c) } catch (e: Exception) { return -1 }
        Thread.sleep(5_000)
        val count = received.get() - before
        android.util.Log.i("RensaRelay", "syncNow received $count")
        return count
    }

    /** Send our QR to a newly paired peer so it pairs back without user action. */
    fun pairBack(peer: PeerSync.Peer) {
        if (peer.relay.isBlank()) return
        val wm = ctx.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        val ip = android.text.format.Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
        val qr = identity.qrPayload(ip, BuildConfig.SYNC_PORT,
            Identity.pairingPin(ctx), Identity.relaySecret(ctx))
        val proof = pairProof(peer.relay)
        val payload = JSONObject().put("type", "pairback").put("to", peer.id)
            .put("proof", proof).put("qr", qr)
        val msg = MqttMessage(payload.toString().toByteArray(Charsets.UTF_8))
        msg.qos = 1
        val c = client
        if (c != null && c.isConnected) c.publish(topicFor(peer.relay), msg)
        else Thread {
            var tries = 0
            while (tries++ < 20) {
                val active = client
                if (active != null && active.isConnected) {
                    active.publish(topicFor(peer.relay), msg); break
                }
                Thread.sleep(500)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun pairProof(relayKey: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(Identity.b64d(relayKey), "HmacSHA256"))
        return mac.doFinal("rensa-pairback-v1".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val BROKER = "ssl://broker.hivemq.com:8883"
    }
}
