package com.mdm.client.data.network

import com.mdm.client.data.network.ReconnectPolicy.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    // ── Backoff exponencial ────────────────────────────────────────────────

    @Test
    fun `el primer reintento espera la base y luego se duplica`() {
        val p = ReconnectPolicy(baseDelayMs = 1_000, maxDelayMs = 60_000)
        val esperas = mutableListOf<Long>()
        repeat(6) {
            esperas += p.nextDelayMs()
            p.recordAttempt()
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L), esperas)
    }

    @Test
    fun `la espera se acota al maximo`() {
        val p = ReconnectPolicy(baseDelayMs = 1_000, maxDelayMs = 60_000)
        repeat(10) { p.recordAttempt() }
        assertEquals(60_000L, p.nextDelayMs())
    }

    @Test
    fun `con miles de intentos no desborda ni devuelve valores negativos`() {
        val p = ReconnectPolicy(baseDelayMs = 1_000, maxDelayMs = 60_000)
        repeat(5_000) { p.recordAttempt() }
        assertEquals(60_000L, p.nextDelayMs())
        assertTrue(p.nextDelayMs() > 0)
    }

    @Test
    fun `conectar reinicia el backoff`() {
        val p = ReconnectPolicy()
        repeat(5) { p.recordAttempt() }
        assertTrue(p.nextDelayMs() > 1_000L)

        p.onConnected()

        assertEquals(0, p.attempts)
        assertEquals(1_000L, p.nextDelayMs())
    }

    // ── Cierre por reemplazo (1008 "Replaced") ─────────────────────────────

    @Test
    fun `cierre 1008 Replaced detiene las reconexiones`() {
        val p = ReconnectPolicy()
        assertEquals(Outcome.STOP_REPLACED, p.onClosed(1008, "Replaced by new connection"))
        assertFalse(p.shouldReconnect)
    }

    @Test
    fun `Replaced se reconoce sin importar mayusculas`() {
        assertEquals(Outcome.STOP_REPLACED, ReconnectPolicy().onClosed(1008, "REPLACED by new connection"))
    }

    @Test
    fun `cierre 1008 por otro motivo si reintenta`() {
        val p = ReconnectPolicy()
        assertEquals(Outcome.RETRY, p.onClosed(1008, "Reconnect too fast"))
        assertTrue(p.shouldReconnect)
    }

    @Test
    fun `otros cierres normales o anormales reintentan`() {
        val p = ReconnectPolicy()
        assertEquals(Outcome.RETRY, p.onClosed(1000, "Cerrando"))
        assertEquals(Outcome.RETRY, p.onClosed(1001, ""))
        assertEquals(Outcome.RETRY, p.onClosed(1006, "abnormal"))
        assertTrue(p.shouldReconnect)
    }

    // ── Rechazo de autenticacion (401/403) ─────────────────────────────────

    @Test
    fun `401 y 403 detienen las reconexiones`() {
        val p401 = ReconnectPolicy()
        assertEquals(Outcome.STOP_AUTH_REJECTED, p401.onFailure(401))
        assertFalse(p401.shouldReconnect)

        val p403 = ReconnectPolicy()
        assertEquals(Outcome.STOP_AUTH_REJECTED, p403.onFailure(403))
        assertFalse(p403.shouldReconnect)
    }

    @Test
    fun `fallos de red sin respuesta HTTP reintentan`() {
        val p = ReconnectPolicy()
        assertEquals(Outcome.RETRY, p.onFailure(null))
        assertTrue(p.shouldReconnect)
    }

    @Test
    fun `errores del servidor 5xx y 404 reintentan porque son transitorios`() {
        val p = ReconnectPolicy()
        assertEquals(Outcome.RETRY, p.onFailure(500))
        assertEquals(Outcome.RETRY, p.onFailure(502))
        assertEquals(Outcome.RETRY, p.onFailure(503))
        assertEquals(Outcome.RETRY, p.onFailure(404))
        assertTrue(p.shouldReconnect)
    }

    // ── Control explicito (connect / disconnect) ───────────────────────────

    @Test
    fun `disconnect explicito detiene y connect vuelve a armar`() {
        val p = ReconnectPolicy()
        p.stop()
        assertFalse(p.shouldReconnect)

        p.start()
        assertTrue(p.shouldReconnect)
    }

    @Test
    fun `tras un rechazo de autenticacion un nuevo connect rearma la politica`() {
        // Escenario real: el servicio se re-registra y llama connect() con el token nuevo.
        val p = ReconnectPolicy()
        p.onFailure(401)
        assertFalse(p.shouldReconnect)

        p.start()

        assertTrue(p.shouldReconnect)
        assertEquals(Outcome.RETRY, p.onFailure(null))
    }
}
