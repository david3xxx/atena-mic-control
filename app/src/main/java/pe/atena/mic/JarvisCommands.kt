
package pe.atena.mic

import java.text.Normalizer
import java.util.Locale

/**
 * Comandos de JARVIS.
 *
 * ACTIVAR: "Vamos"
 * DETENER: "Cambio y fuera"
 *
 * "Jarvis" ya no es una palabra de activación.
 */
object JarvisCommands {

    sealed class Command {
        data object Open : Command()
        data object Exit : Command()

        data class Volume(
            val kind: String,
            val percent: Int = 5
        ) : Command()
    }

    private fun norm(raw: String): String {
        return Normalizer.normalize(
            raw.lowercase(Locale.ROOT),
            Normalizer.Form.NFD
        )
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9% ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun parse(options: List<String>): Command? {

        for (raw in options) {

            val s = norm(raw)

            // Apagado sin necesidad de decir "Vamos".
            if (
                s == "cambio y fuera" ||
                s == "cambio fuera" ||
                s == "vamos cambio y fuera"
            ) {
                return Command.Exit
            }

            // Activación mediante una palabra aislada.
            if (
                s == "vamos" ||
                s == "vamos vamos" ||
                s == "hey vamos" ||
                s == "oye vamos"
            ) {
                return Command.Open
            }

            if (!s.startsWith("vamos ")) {
                continue
            }

            val tail =
                s.removePrefix("vamos ").trim()

            if (
                tail == "fuera" ||
                tail == "apagar"
            ) {
                return Command.Exit
            }

            if (
                tail == "silencio" ||
                tail == "silenciar" ||
                tail == "mute"
            ) {
                return Command.Volume(
                    "mute",
                    0
                )
            }

            val value = Regex("(\\d{1,3})\\s*%?")
                .find(tail)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
                ?.coerceIn(0, 100)
                ?: when {
                    "diez" in tail -> 10
                    "cinco" in tail -> 5
                    else -> 5
                }

            if (
                tail.contains("sube") ||
                tail.contains("subir") ||
                tail.contains("aumenta")
            ) {
                return Command.Volume(
                    "up",
                    value
                )
            }

            if (
                tail.contains("baja") ||
                tail.contains("bajar") ||
                tail.contains("reduce")
            ) {
                return Command.Volume(
                    "down",
                    value
                )
            }

            if (
                tail.contains("volumen al") ||
                tail.contains("volumen a ")
            ) {
                return Command.Volume(
                    "set",
                    value
                )
            }
        }

        return null
    }
}
