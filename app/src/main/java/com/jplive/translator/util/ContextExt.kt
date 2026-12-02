package com.jplive.translator.util

import android.content.Context

/** getSystemService tipado y no nulo (los servicios del sistema usados aquí siempre existen). */
inline fun <reified T : Any> Context.systemService(): T =
    requireNotNull(getSystemService(T::class.java)) { "Servicio no disponible: ${T::class.java.simpleName}" }
