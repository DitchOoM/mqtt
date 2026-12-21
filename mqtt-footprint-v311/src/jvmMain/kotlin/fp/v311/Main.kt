package fp.v311

import kotlinx.coroutines.runBlocking

// R8's root. The argument test keeps the shrinker from folding the call away.
fun main(args: Array<String>) {
    if (args.size > 7) runBlocking { probe() }
}
