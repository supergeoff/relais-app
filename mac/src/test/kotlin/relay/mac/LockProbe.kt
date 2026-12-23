package relay.mac

import java.nio.file.Path

/** Run by FilesTest in a process of its own. */
fun main(args: Array<String>) {
    println(if (lock(Path.of(args[0])) == null) "refused" else "taken")
}
