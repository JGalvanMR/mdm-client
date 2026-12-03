package com.mdm.client.core

import com.mdm.client.BuildConfig

/**
 * Lo que la app declara al servidor sobre sí misma en cada petición HTTP y al abrir el WebSocket.
 *
 * El servidor usa [PROTOCOL_VERSION] para saber qué comandos y formatos entiende este cliente; un cliente que
 * no envía la cabecera se asume en la versión 1. Súbela solo al romper compatibilidad con el servidor
 * (ver CommandCatalog.ProtocolVersion en MDMServer).
 */
object ClientInfo {
    const val PROTOCOL_VERSION = 1

    const val HEADER_PROTOCOL = "X-Mdm-Protocol"
    const val HEADER_APP_VERSION = "X-Mdm-App-Version"

    /** Versión de la app tal como la valida el servidor: solo letras, dígitos y . - _ + (máx. 50). */
    val appVersion: String = sanitize(BuildConfig.VERSION_NAME)

    internal fun sanitize(raw: String): String =
            raw.filter { it.isLetterOrDigit() && it.code < 128 || it in ".-_+" }.take(50)
}
