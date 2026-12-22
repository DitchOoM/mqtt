package com.ditchoom.mqtt.client

import kotlin.test.Test
import kotlin.test.assertIs

/** What the types offer without a store: 5.0 has no way to resume a session this client keeps no state for ([MQTT-3.2.2-4]). */
class SessionPolicyTypesTest {
    private fun compile(line: String) =
        CompileProbe.compile(
            "package probe\nimport com.ditchoom.mqtt.*\nimport com.ditchoom.mqtt.v311.*\nimport com.ditchoom.mqtt.v5.*\nfun f() = $line\n",
        )

    private fun compiles(line: String) {
        val r = compile(line)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    @Test
    fun aFiveOhClientCannotAskToAlwaysResume() {
        assertIs<CompileProbe.Result.Refused>(compile("Mqtt5Connect(\"a\").withSessionPolicy(SessionPolicy.AlwaysResume)"))
    }

    @Test
    fun everyOtherPolicyCanBeSetAndSetBack() {
        compiles("Mqtt5Connect(\"a\").withSessionPolicy(SessionPolicy.AlwaysClean).withSessionPolicy(SessionPolicy.Automatic)")
        compiles("Mqtt311Connect(\"a\").withSessionPolicy(SessionPolicy.AlwaysResume).withSessionPolicy(SessionPolicy.Automatic)")
        compiles("Mqtt5Connect(\"a\").withSessionPolicy(Mqtt5Connect(\"b\").sessionPolicy)")
    }
}
