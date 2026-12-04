
package pe.atena.mic

import java.text.Normalizer
import java.util.Locale

/**
 * Compatibilidad de JARVIS con las interfaces
 * clásicas y nuevas de ChatGPT para Android.
 */
object SdUiRules {

    fun normalized(value: CharSequence?): String {
        return Normalizer.normalize(
            value?.toString()
                .orEmpty()
                .lowercase(Locale.ROOT)
                .trim(),
            Normalizer.Form.NFD
        )
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("\\s+"), " ")
    }

    /**
     * Identifica el chat SD sin confundirlo
     * con textos de las conversaciones.
     */
    fun isSdTitle(value: CharSequence?): Boolean {
        val s = normalized(value)

        return s == "sd" ||
            s == "sd fijado" ||
            s == "sd pinned" ||
            s == "sd, pinned"
    }

    /**
     * Reconoce las variantes del menú lateral.
     */
    fun isNavigationButton(
        value: CharSequence?
    ): Boolean {
        val s = normalized(value)

        if (s.isBlank()) return false

        val labels = listOf(
            "abrir barra lateral",
            "abrir la barra lateral",
            "mostrar barra lateral",
            "open sidebar",
            "show sidebar",
            "toggle sidebar",
            "navigation drawer",
            "open drawer",
            "abrir menu",
            "open menu",
            "menu de navegacion",
            "menu de chats",
            "historial de chats",
            "chat history",
            "open chat history",
            "abrir historial",
            "mostrar historial",
            "abrir chats",
            "open chats",
            "show chats",
            "todas las conversaciones",
            "all conversations",
            "open navigation",
            "show navigation",
            "mostrar menu",
            "menu lateral",
            "panel lateral"
        )

        return labels.any { s.contains(it) } ||
            s == "menu" ||
            s == "chats" ||
            s == "sidebar"
    }

    /**
     * Identifica el inicio del modo de voz,
     * incluyendo denominaciones Voice y Live.
     *
     * No debe confundirlo con dictado de texto.
     */
    fun isStartVoiceButton(
        value: CharSequence?
    ): Boolean {
        val s = normalized(value)

        if (s.isBlank()) return false

        val excluded = listOf(
            "dictad",
            "dictat",
            "transcrib",
            "record audio",
            "grabar audio",
            "voice typing",
            "speech to text",
            "voice input",
            "introduccion por voz",
            "entrada por voz",
            "finalizar voz",
            "terminar voz",
            "end voice",
            "exit voice",
            "stop voice",
            "mute microphone",
            "unmute microphone",
            "silenciar microfono",
            "activar microfono",
            "finalizar llamada",
            "end call",
            "hang up"
        )

        if (excluded.any { s.contains(it) }) {
            return false
        }

        val voiceLabels = listOf(
            "iniciar voz",
            "iniciar conversacion de voz",
            "empezar conversacion de voz",
            "comenzar conversacion de voz",
            "abrir modo voz",
            "modo de voz",
            "voice mode",
            "start voice",
            "start a voice conversation",
            "start voice conversation",
            "start voice chat",
            "open voice",
            "chat de voz",
            "conversacion de voz",
            "hablar con chatgpt",
            "hablar por voz",
            "iniciar chat de voz",
            "comenzar chat de voz",
            "start talking",
            "start speaking",
            "voice conversation",
            "voice chat",
            "live voice",
            "voice live",
            "chatgpt live",
            "start live",
            "start live voice",
            "iniciar live",
            "iniciar modo live",
            "abrir live",
            "modo live",
            "voz en vivo",
            "conversacion en vivo",
            "conversacion en directo",
            "hablar en vivo",
            "empezar a hablar",
            "comenzar a hablar"
        )

        return voiceLabels.any { s.contains(it) } ||
            s == "voz" ||
            s == "voice" ||
            s == "live" ||
            s == "hablar"
    }

    /**
     * Reconoce el cuadro de escritura.
     */
    fun isChatComposer(
        value: CharSequence?
    ): Boolean {
        val s = normalized(value)

        val composerLabels = listOf(
            "preguntar a chatgpt",
            "ask chatgpt",
            "mensaje a chatgpt",
            "message chatgpt",
            "pregunta lo que quieras",
            "ask anything",
            "escribe un mensaje",
            "escribir un mensaje",
            "send a message",
            "enviar un mensaje",
            "escribe algo",
            "write a message",
            "message chatgpt"
        )

        return composerLabels.any { s == it }
    }

    /**
     * Detecta que una conversación de voz
     * ya está activa.
     */
    fun isActiveVoiceIndicator(
        value: CharSequence?
    ): Boolean {
        val s = normalized(value)

        if (s.isBlank()) return false

        val labels = listOf(
            "finalizar conversacion de voz",
            "salir del modo de voz",
            "terminar voz",
            "end voice",
            "exit voice",
            "stop voice conversation",
            "mute microphone",
            "silenciar microfono",
            "leave voice",
            "finalizar llamada",
            "terminar llamada",
            "end call",
            "hang up",
            "leave call",
            "end live",
            "exit live",
            "stop live",
            "salir de live",
            "finalizar live",
            "terminar live",
            "desactivar microfono",
            "mute mic"
        )

        return labels.any { s.contains(it) }
    }
}
