package com.mdm.client.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientInfoTest {

    @Test
    fun `el protocolo es positivo y las cabeceras coinciden con las del servidor`() {
        assertTrue(ClientInfo.PROTOCOL_VERSION >= 1)
        assertEquals("X-Mdm-Protocol", ClientInfo.HEADER_PROTOCOL)
        assertEquals("X-Mdm-App-Version", ClientInfo.HEADER_APP_VERSION)
    }

    @Test
    fun `una version normal no se modifica`() {
        assertEquals("1.2.0-debug+5", ClientInfo.sanitize("1.2.0-debug+5"))
    }

    @Test
    fun `se descartan los caracteres que el servidor rechazaria`() {
        // El servidor descarta TODA la cabecera si trae espacios o saltos de línea, y OkHttp lanza excepción
        // con saltos de línea en una cabecera: se filtra antes de enviar.
        assertEquals("1.0Set-Cookiex", ClientInfo.sanitize("1.0\nSet-Cookie: x"))
        assertEquals("v10", ClientInfo.sanitize("v 1 0"))
    }

    @Test
    fun `la version se acota a 50 caracteres`() {
        assertEquals(50, ClientInfo.sanitize("9".repeat(80)).length)
    }

    @Test
    fun `la version de la app que se envia es valida`() {
        assertEquals(ClientInfo.appVersion, ClientInfo.sanitize(ClientInfo.appVersion))
    }
}
