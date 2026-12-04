
package pe.atena.mic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pruebas de comandos de JARVIS.
 *
 * ACTIVAR: Vamos
 * DETENER: Cambio y fuera
 *
 * La palabra Jarvis ya no activa la aplicación.
 */
class JarvisCommandsTest {

    @Test
    fun open() {
        assertEquals(
            JarvisCommands.Command.Open,
            JarvisCommands.parse(
                listOf("Vamos")
            )
        )
    }

    @Test
    fun openUppercase() {
        assertEquals(
            JarvisCommands.Command.Open,
            JarvisCommands.parse(
                listOf("VAMOS")
            )
        )
    }

    @Test
    fun openWithPunctuation() {
        assertEquals(
            JarvisCommands.Command.Open,
            JarvisCommands.parse(
                listOf("¡Vamos!")
            )
        )
    }

    @Test
    fun openRepeated() {
        assertEquals(
            JarvisCommands.Command.Open,
            JarvisCommands.parse(
                listOf("Vamos vamos")
            )
        )
    }

    @Test
    fun openWithHey() {
        assertEquals(
            JarvisCommands.Command.Open,
            JarvisCommands.parse(
                listOf("Hey vamos")
            )
        )
    }

    @Test
    fun exit() {
        assertEquals(
            JarvisCommands.Command.Exit,
            JarvisCommands.parse(
                listOf("Cambio y fuera")
            )
        )
    }

    @Test
    fun exitUppercase() {
        assertEquals(
            JarvisCommands.Command.Exit,
            JarvisCommands.parse(
                listOf("CAMBIO Y FUERA")
            )
        )
    }

    @Test
    fun exitWithoutY() {
        assertEquals(
            JarvisCommands.Command.Exit,
            JarvisCommands.parse(
                listOf("Cambio fuera")
            )
        )
    }

    @Test
    fun exitWithVamos() {
        assertEquals(
            JarvisCommands.Command.Exit,
            JarvisCommands.parse(
                listOf("Vamos cambio y fuera")
            )
        )
    }

    @Test
    fun up() {
        assertEquals(
            JarvisCommands.Command.Volume("up", 5),
            JarvisCommands.parse(
                listOf("Vamos sube el volumen 5%")
            )
        )
    }

    @Test
    fun down() {
        assertEquals(
            JarvisCommands.Command.Volume("down", 5),
            JarvisCommands.parse(
                listOf(
                    "Vamos baja el volumen cinco por ciento"
                )
            )
        )
    }

    @Test
    fun set() {
        assertEquals(
            JarvisCommands.Command.Volume("set", 50),
            JarvisCommands.parse(
                listOf("Vamos volumen al 50%")
            )
        )
    }

    @Test
    fun mute() {
        assertEquals(
            JarvisCommands.Command.Volume("mute", 0),
            JarvisCommands.parse(
                listOf("Vamos silencio")
            )
        )
    }

    @Test
    fun oldJarvisDoesNotActivate() {
        assertNull(
            JarvisCommands.parse(
                listOf("Jarvis")
            )
        )
    }

    @Test
    fun oldExitDoesNotActivate() {
        assertNull(
            JarvisCommands.parse(
                listOf("Javis fuera")
            )
        )
    }

    @Test
    fun noFalseTrigger() {
        assertNull(
            JarvisCommands.parse(
                listOf("Washington")
            )
        )
    }

    @Test
    fun unrelatedConversation() {
        assertNull(
            JarvisCommands.parse(
                listOf(
                    "Hoy vamos a estudiar medicina"
                )
            )
        )
    }
}
