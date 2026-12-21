package fp.v5

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

@OptIn(DelicateCoroutinesApi::class)
fun main() {
    if (js("process.argv.length > 7") as Boolean) GlobalScope.launch { probe() }
}
