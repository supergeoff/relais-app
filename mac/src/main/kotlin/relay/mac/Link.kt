package relay.mac

import relay.Phone
import relay.link.ToPhone

/** What one linked page may tell the phone. */
interface Liaison {
    fun lost()
    fun receive(message: ToPhone)
    fun audio(turn: Int, pcm16k: ByteArray)
}

/** The phone as the local server sees it. */
fun interface PhoneLink {
    fun connected(sessionId: String): Liaison
}

/** The only place that calls the phone for the server. */
internal fun Phone.link() = PhoneLink { sessionId ->
    val link = connected(sessionId)
    object : Liaison {
        override fun lost() {
            this@link.lost(link)
        }
        override fun receive(message: ToPhone) = this@link.receive(link, message)
        override fun audio(turn: Int, pcm16k: ByteArray) = this@link.audio(link, turn, pcm16k)
    }
}
