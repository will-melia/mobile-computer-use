package com.mobilecomputeruse.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What the pairing screen shows. */
sealed interface PairingState {
    data object Closed : PairingState
    data class Open(val code: String) : PairingState
    data class Paired(val name: String) : PairingState
    data object Expired : PairingState
    data object TooManyTries : PairingState
}

/**
 * Lets a computer prove it knows the code on the phone's screen, and hands it a token. Both proofs cover the
 * certificate the computer saw, so somebody in the middle with another certificate gets nothing.
 * [now] is a clock in ms that never jumps.
 */
class Pairing(private val now: () -> Long) {
    private val random = SecureRandom()
    private val mutableState = MutableStateFlow<PairingState>(PairingState.Closed)
    val state: StateFlow<PairingState> = mutableState.asStateFlow()

    private var code: String? = null
    private var expires = 0L
    private var wrong = 0

    /** Starts a new code, replacing any older one, and returns it as XXXX-XXXX-XXXX. */
    @Synchronized
    fun open(): String {
        val new = String(CharArray(12) { ALPHABET[random.nextInt(ALPHABET.length)] })
        code = new
        expires = now() + VALID_MS
        wrong = 0
        return new.chunked(4).joinToString("-").also { mutableState.value = PairingState.Open(it) }
    }

    @Synchronized
    fun close() = end(PairingState.Closed)

    /** Time left for the countdown; 0 when no code is open. There is no timer: calling this is what turns [state] to Expired. */
    @Synchronized
    fun secondsLeft(): Int {
        if (code == null) return 0
        val left = expires - now()
        if (left <= 0) end(PairingState.Expired)
        return if (left <= 0) 0 else ((left + 999) / 1000).toInt()
    }

    /** Answers the body of a POST /pair. [save] gets the token's hash and the computer's name. */
    @Synchronized
    fun answer(body: String, fingerprint: String, device: String, save: (tokenHash: String, name: String) -> Unit): Reply {
        secondsLeft()
        val code = code ?: return refuse("No pairing code is open. Start pairing in the app on the phone first.")
        val request = try {
            JSONObject(body)
        } catch (_: JSONException) {
            return refuse("Bad pairing request.")
        } catch (_: StackOverflowError) {
            return refuse("Bad pairing request.")
        }
        val nonce = request.opt("nonce") as? String
        val proof = request.opt("proof") as? String
        if (nonce == null || proof == null || !nonce.matches(NONCE)) return refuse("Bad pairing request.")

        if (!same(proof, hmacHex(code, "client|$fingerprint|$nonce"))) {
            if (++wrong < MAX_WRONG) return refuse("Wrong pairing code.")
            end(PairingState.TooManyTries)
            return refuse("Too many wrong tries. Start pairing on the phone again for a new code.")
        }
        val name = cleanName(request.opt("name") as? String)
        val token = ByteArray(32).also(random::nextBytes).hex()
        save(sha256Hex(token.toByteArray()), name)
        end(PairingState.Paired(name))
        return Reply(
            200,
            JSONObject().put("token", token).put("proof", hmacHex(code, "server|$fingerprint|$nonce|$token"))
                .put("device", device).toString()
        )
    }

    private fun end(result: PairingState) {
        code = null
        mutableState.value = result
    }

    private fun refuse(message: String) = Reply(403, JSONObject().put("error", message).toString())

    /** The name is shown in the app, so no line breaks or invisible direction marks. */
    private fun cleanName(name: String?) = name.orEmpty()
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .trim().take(40).ifEmpty { "Computer" }

    private companion object {
        const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        const val VALID_MS = 5 * 60_000L
        const val MAX_WRONG = 5
        val NONCE = Regex("[0-9a-f]{32}")
    }
}

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

fun sha256Hex(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).hex()

fun hmacHex(key: String, message: String) = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key.toByteArray(), algorithm))
    doFinal(message.toByteArray()).hex()
}

/** Whether [token] belongs to one of these token hashes. Takes the same time whichever one matches. */
fun knownToken(token: String, hashes: Collection<String>): Boolean {
    val hash = sha256Hex(token.toByteArray())
    return hashes.fold(false) { found, known -> same(hash, known) or found }
}

private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
