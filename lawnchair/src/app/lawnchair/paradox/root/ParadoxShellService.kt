package app.lawnchair.paradox.root

import android.os.Process
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Privileged shell service hosted by Shizuku (runs as uid 2000 ADB shell on
 * non-rooted Android 15 devices via Wireless Debugging, or uid 0 when Shizuku
 * is started with root).
 */
@Keep
class ParadoxShellService : IParadoxShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun execCommand(command: String?): Array<String> {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) {
            return arrayOf("1", "Empty command")
        }
        return try {
            val process = ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val output = BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                reader.readText()
            }
            val exitCode = process.waitFor()
            arrayOf(exitCode.toString(), output.trimEnd())
        } catch (t: Throwable) {
            arrayOf("1", t.message ?: t.javaClass.simpleName)
        }
    }
}
