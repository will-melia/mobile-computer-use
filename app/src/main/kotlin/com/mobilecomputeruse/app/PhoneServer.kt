package com.mobilecomputeruse.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.security.auth.x500.X500Principal

/** [address] is the phone's Wi-Fi address with the port, or null without Wi-Fi. */
data class ServerState(val running: Boolean = false, val address: String? = null, val error: String? = null)

/** Serves [tools] to paired computers on the local network. */
class PhoneServer(context: Context, private val store: Store, private val tools: Tools) {
    private val context = context.applicationContext
    private var run: Run? = null

    /** Safe to call twice, and from the main thread: all work happens on a thread of its own. */
    @Synchronized
    fun start() {
        if (run != null) return
        run = Run().also {
            synchronized(lock) { active = it }
            it.start()
        }
    }

    @Synchronized
    fun stop() {
        run?.end()
        run = null
    }

    /** One start-to-stop. Setup, network changes and cleanup all happen on this thread, so they cannot overlap. */
    private inner class Run : Thread("phone-server") {
        @Volatile private var stopped = false
        private val changed = Semaphore(0)
        private val wifi = ConcurrentHashMap<Network, String>()
        private var advert: Advert? = null

        fun end() {
            synchronized(lock) {
                if (active === this) {
                    active = null
                    mutableState.value = ServerState()
                }
            }
            stopped = true
            changed.release() // in case something swallows the interrupt
            interrupt()
        }

        private fun publish(new: ServerState) = synchronized(lock) { if (active === this) mutableState.value = new }

        override fun run() {
            var pause = 250L
            while (!stopped) {
                try {
                    serve()
                } catch (_: InterruptedException) {
                } catch (e: Exception) {
                    // The port may still belong to the previous run, and the keystore can be busy, so keep trying.
                    Log.w(TAG, "Server could not start", e)
                    if (pause >= 1_000) publish(ServerState(error = "Could not start: ${e.message ?: e.javaClass.simpleName}"))
                    runCatching { sleep(pause) }
                    pause = (pause * 2).coerceAtMost(30_000)
                }
            }
        }

        private fun serve() {
            val (key, certificate) = identity()
            val fingerprint = sha256Hex(certificate.encoded)
            val secure = tls(key, certificate)
            val mcp = Mcp(tools, context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0")
            // No WifiLock: since Android 14 every mode only works with the screen on and this app in front.
            // Without a multicast lock Wi-Fi drops the mDNS questions that let computers find the phone.
            val multicast = context.getSystemService(WifiManager::class.java).createMulticastLock(TAG)
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
                    val ip = link.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
                    if (ip == null) wifi.remove(network) else wifi[network] = ip
                    changed.release()
                }

                override fun onLost(network: Network) {
                    wifi.remove(network)
                    changed.release()
                }
            }
            val http = HttpServer(
                listen(PORT),
                secure = { socket -> awake { secure(socket) } },
                authorized = { token -> knownToken(token, store.computers.keys) },
                mcp = { body -> awake { mcp.handle(body) } },
                pair = { body -> pairing.answer(body, fingerprint, Build.MODEL, store::addComputer) },
            )
            try {
                http.start()
                multicast.acquire()
                connectivity.registerNetworkCallback(
                    NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback
                )
                while (!stopped) {
                    val ip = wifi.values.firstOrNull()
                    publish(ServerState(running = true, address = ip?.let { "$it:$PORT" }))
                    advertise(ip)
                    if (advert?.failed == true) changed.tryAcquire(30, TimeUnit.SECONDS) else changed.acquire()
                    changed.drainPermits()
                }
            } finally {
                runCatching { connectivity.unregisterNetworkCallback(callback) }
                advertise(null)
                if (multicast.isHeld) multicast.release()
                http.stop()
                wifi.clear()
            }
        }

        /** Keeps the mDNS entry in step with the Wi-Fi address, and tries a failed one again. */
        private fun advertise(ip: String?) {
            val old = advert
            if (old?.ip == ip && old?.failed != true) return
            val nsd = context.getSystemService(NsdManager::class.java)
            if (old != null) runCatching { nsd.unregisterService(old) } // throws if registering failed
            advert = ip?.let(::Advert)?.also { new ->
                val info = NsdServiceInfo().apply {
                    serviceName = Build.MODEL
                    serviceType = SERVICE_TYPE
                    port = PORT
                }
                runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, new) }.onFailure { new.failed = true }
            }
        }

        private inner class Advert(val ip: String) : NsdManager.RegistrationListener {
            @Volatile var failed = false

            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                Log.w(TAG, "mDNS registration failed: $error")
                failed = true
                changed.release()
            }

            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
        }
    }

    /** With the screen off, the CPU could otherwise go to sleep in the middle of a request. */
    private fun <T> awake(block: () -> T): T {
        val lock = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:request")
        lock.setReferenceCounted(false)
        lock.acquire(2 * 60_000L)
        try {
            return block()
        } finally {
            lock.release()
        }
    }

    companion object {
        const val PORT = 8722
        private const val SERVICE_TYPE = "_computeruse._tcp"
        private const val TAG = "PhoneServer"
        private const val ALIAS = "phone-server"

        private val lock = Any()
        private var active: Run? = null
        private val mutableState = MutableStateFlow(ServerState())
        val state: StateFlow<ServerState> = mutableState.asStateFlow()

        /** Shared by the server and the pairing screen. */
        val pairing = Pairing(SystemClock::elapsedRealtime)

        /** The key and certificate computers pin. The key never leaves the phone's secure hardware. */
        private fun identity(): Pair<PrivateKey, X509Certificate> {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            try {
                val key = keyStore.getKey(ALIAS, null) as? PrivateKey
                val certificate = keyStore.getCertificate(ALIAS) as? X509Certificate
                if (key != null && certificate != null) {
                    // A key can load and still not work, so sign something the way TLS will.
                    Signature.getInstance("NONEwithECDSA").run {
                        initSign(key)
                        update(ByteArray(32))
                        sign()
                    }
                    return key to certificate
                }
            } catch (e: GeneralSecurityException) {
                val busy = generateSequence<Throwable>(e) { it.cause }.any { it is android.security.KeyStoreException && it.isTransientFailure }
                if (busy) throw e
                // Gone for good. The new certificate makes every paired computer fail its pin check, as it should:
                // they have to pair again, and their old entries stay in the app's list until the user removes them.
                Log.w(TAG, "The server key is unusable, making a new one", e)
            }
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // TLS hashes by itself and asks for a raw signature, which is DIGEST_NONE.
                .setDigests(
                    KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512,
                )
                .setCertificateSubject(X500Principal("CN=Mobile Computer Use"))
                .setCertificateNotAfter(Date(4_070_908_800_000)) // 2099
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
            return keyStore.getKey(ALIAS, null) as PrivateKey to keyStore.getCertificate(ALIAS) as X509Certificate
        }
    }
}
