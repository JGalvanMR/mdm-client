package com.mdm.client.data.network

/**
 * Política de reconexión del WebSocket, sin dependencias de Android para poder probarla con JUnit.
 *
 * Decide cuánto esperar entre intentos (backoff exponencial con tope) y, ante un cierre o fallo,
 * si conviene reintentar o detenerse:
 *  - cierre 1008 "Replaced": otra instancia del mismo dispositivo tomó la conexión. Reintentar haría que
 *    las dos se expulsen mutuamente en bucle → DETENER.
 *  - HTTP 401/403 en el handshake: el servidor rechazó el token (revocado, dispositivo borrado, BD
 *    reiniciada). Reintentar con el mismo token nunca funcionará → DETENER y pedir re-registro.
 *  - cualquier otro cierre o fallo de red: REINTENTAR.
 */
class ReconnectPolicy(
        private val baseDelayMs: Long = 1_000L,
        private val maxDelayMs: Long = 60_000L
) {
    enum class Outcome {
        RETRY,
        STOP_REPLACED,
        STOP_AUTH_REJECTED
    }

    /** Intentos de reconexión ya lanzados desde el último éxito. */
    var attempts: Int = 0
        private set

    /** true tras disconnect() explícito, cierre por reemplazo o rechazo de autenticación. */
    var stopped: Boolean = false
        private set

    val shouldReconnect: Boolean
        get() = !stopped

    /** El usuario/servicio pide conectar: se rearma la política. */
    fun start() {
        stopped = false
    }

    /** disconnect() explícito: no reintentar. */
    fun stop() {
        stopped = true
    }

    /** Conexión establecida: el backoff vuelve a empezar. */
    fun onConnected() {
        attempts = 0
    }

    /** Espera antes del próximo intento: base·2^intentos, acotada a [maxDelayMs]. */
    fun nextDelayMs(): Long {
        // Exponente acotado: evita desbordar Long con muchos intentos seguidos.
        val exp = attempts.coerceIn(0, 30)
        val delay = baseDelayMs * (1L shl exp)
        return if (delay <= 0L || delay > maxDelayMs) maxDelayMs else delay
    }

    /** Se lanzó efectivamente un intento de reconexión. */
    fun recordAttempt() {
        attempts++
    }

    /** El servidor (o el sistema) cerró el socket con [code]/[reason]. */
    fun onClosed(code: Int, reason: String): Outcome {
        if (code == CLOSE_POLICY_VIOLATION && reason.contains("Replaced", ignoreCase = true)) {
            stopped = true
            return Outcome.STOP_REPLACED
        }
        return Outcome.RETRY
    }

    /** Falló la conexión; [httpStatus] es el código de la respuesta del handshake, si la hubo. */
    fun onFailure(httpStatus: Int?): Outcome {
        if (httpStatus == 401 || httpStatus == 403) {
            stopped = true
            return Outcome.STOP_AUTH_REJECTED
        }
        return Outcome.RETRY
    }

    companion object {
        const val CLOSE_POLICY_VIOLATION = 1008
    }
}
