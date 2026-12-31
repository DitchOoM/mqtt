package com.ditchoom.mqtt.client

import com.ditchoom.address.HostProblem
import com.ditchoom.address.PortProblem
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `mqtt://` and `mqtts://`, the only two spellings; the scheme decides about TLS and nothing else does. */
class MqttAddressTests {
    private fun parsed(text: String): MqttAddress = MqttAddress.parse(text).fold({ it }, { error("'$text' is refused: $it") })

    private fun refused(text: String): BadMqttAddress = MqttAddress.parse(text).fold({ error("'$text' is accepted as $it") }, { it })

    @Test
    fun mqttIsClearTextOnPort1883() {
        val address = assertIs<MqttAddress.Plain>(parsed("mqtt://broker.example"))
        assertEquals("broker.example:1883", address.broker.toString())
    }

    @Test
    fun mqttsIsTlsOnPort8883() {
        val address = assertIs<MqttAddress.Secure>(parsed("mqtts://broker.example"))
        assertEquals("broker.example:8883", address.broker.toString())
        assertEquals(TlsConfig.Default, address.tls)
    }

    @Test
    fun aPortIsTakenAsGiven() {
        assertEquals("broker.example:1884", parsed("mqtt://broker.example:1884").broker.toString())
        assertEquals("broker.example:443", parsed("mqtts://broker.example:443").broker.toString())
        assertEquals("broker.example:65535", parsed("mqtt://broker.example:65535").broker.toString())
        assertEquals("broker.example:1", parsed("mqtt://broker.example:1").broker.toString())
    }

    @Test
    fun thePortNeverDecidesAboutTls() {
        assertIs<MqttAddress.Plain>(parsed("mqtt://broker.example:8883"))
        assertIs<MqttAddress.Secure>(parsed("mqtts://broker.example:1883"))
        assertIs<MqttAddress.Plain>(parsed("mqtt://broker.example:443"))
    }

    @Test
    fun theSchemeIsReadInAnyCase() {
        assertIs<MqttAddress.Plain>(parsed("MQTT://broker.example"))
        assertIs<MqttAddress.Secure>(parsed("MQTTS://broker.example"))
        assertIs<MqttAddress.Secure>(parsed("MqTtS://broker.example:9999"))
    }

    @Test
    fun anIpv6LiteralIsInBracketsWithOrWithoutAPort() {
        assertEquals("[::1]:1883", parsed("mqtt://[::1]").broker.toString())
        assertEquals("[::1]:2000", parsed("mqtt://[::1]:2000").broker.toString())
        assertEquals("[2001:db8::7]:8883", parsed("mqtts://[2001:db8::7]").broker.toString())
        assertIs<MqttAddress.Secure>(parsed("mqtts://[2001:db8::7]:8884"))
    }

    @Test
    fun anIpv4LiteralAndLocalhostAreHosts() {
        assertEquals("127.0.0.1:1883", parsed("mqtt://127.0.0.1").broker.toString())
        assertEquals("localhost:1883", parsed("mqtt://localhost").broker.toString())
    }

    @Test
    fun anIpv6LiteralWithAPortNeedsItsBrackets() {
        assertEquals(BadMqttAddress.UnbracketedIpv6, refused("mqtt://::1:1883"))
        assertEquals(BadMqttAddress.UnbracketedIpv6, refused("mqtts://2001:db8::7:8883"))
        assertEquals(BadMqttAddress.UnbracketedIpv6, refused("mqtt://h:1883:1"))
    }

    @Test
    fun aBracketThatDoesNotCloseOrHoldsNoAddressIsABadHost() {
        assertIs<BadMqttAddress.BadHost>(refused("mqtt://[::1"))
        assertIs<BadMqttAddress.BadHost>(refused("mqtt://[::1]x"))
        assertIs<BadMqttAddress.BadHost>(refused("mqtt://[not-an-address]"))
    }

    @Test
    fun noHostIsRefused() {
        assertEquals(BadMqttAddress.NoHost, refused("mqtt://"))
        assertEquals(BadMqttAddress.NoHost, refused("mqtts://"))
        assertEquals(BadMqttAddress.NoHost, refused("mqtt://:1883"))
        assertEquals(BadMqttAddress.NoHost, refused("mqtt://[]"))
        assertEquals(BadMqttAddress.NoHost, refused("mqtt:///topic"))
    }

    @Test
    fun aPathAQueryOrAFragmentIsRefused() {
        for (text in listOf(
            "mqtt://h/",
            "mqtt://h/x",
            "mqtt://h:1883/",
            "mqtt://h?a=1",
            "mqtt://h:1883?a",
            "mqtt://h#f",
            "mqtts://h/a/b?c#d",
        )) {
            assertEquals(BadMqttAddress.PathOrQuery, refused(text), text)
        }
    }

    @Test
    fun aLoginInTheAddressIsRefusedAndTheFailureHoldsNoPassword() {
        for (text in listOf(
            "mqtt://user@h",
            "mqtt://user:hunter2@h",
            "mqtts://:hunter2@h:8883",
            "mqtt://user:hunter2@h/path",
            "mqtt://a@b@h",
        )) {
            val why = refused(text)
            assertEquals(BadMqttAddress.LoginInAddress, why, text)
            assertFalse("hunter2" in why.toString())
            assertFalse("user" in why.toString())
        }
    }

    @Test
    fun anOtherSchemeIsRefusedWhateverItMeans() {
        for (scheme in listOf("tcp", "ssl", "tls", "mqtt+tls", "mqtt+ssl", "mqtts+tcp", "http", "https", "ws", "wss", "mqttss", "")) {
            val why = assertIs<BadMqttAddress.UnknownScheme>(refused("$scheme://h"), scheme)
            assertEquals(scheme, why.scheme)
        }
    }

    @Test
    fun aVeryLongSchemeIsCutInTheFailure() {
        val why = assertIs<BadMqttAddress.UnknownScheme>(refused("x".repeat(500) + "://h"))
        assertEquals(16, why.scheme.length)
    }

    @Test
    fun aTextWithNoSchemeIsRefused() {
        for (text in listOf(
            "",
            "broker.example",
            "broker.example:1883",
            "//broker.example",
            "mqtt:/h",
            "mqtt:h",
            "user:hunter2@broker.example",
        )) {
            assertEquals(BadMqttAddress.NoScheme, refused(text), text)
        }
    }

    @Test
    fun aPercentSignIsNotDecodedAndNotAHost() {
        assertEquals(BadHost, kindOfHost(refused("mqtt://ho%73t")))
        assertEquals(BadHost, kindOfHost(refused("mqtt://%31%32%37.0.0.1")))
        assertEquals(BadHost, kindOfHost(refused("mqtt://[fe80::1%25eth0]")))
        assertEquals(BadHost, kindOfHost(refused("mqtt://[fe80::1%eth0]")))
        assertIs<BadMqttAddress.BadPort>(refused("mqtt://h:%31%38%38%33"))
        assertIs<BadMqttAddress.BadPort>(refused("mqtt://h:18%38"))
    }

    private object BadHost

    private fun kindOfHost(why: BadMqttAddress): Any = if (why is BadMqttAddress.BadHost) BadHost else why

    @Test
    fun aHostWithAForbiddenCharacterIsABadHost() {
        for (text in listOf("mqtt://a b", "mqtt://a..b", "mqtt://.a", "mqtt://a!b", "mqtt://1.2.3", "mqtt://256.1.1.1")) {
            assertIs<BadMqttAddress.BadHost>(refused(text), text)
        }
        assertEquals(HostProblem.Empty, assertIs<BadMqttAddress.BadHost>(refused("mqtt://.")).problem)
    }

    @Test
    fun aWrongPortIsRefusedWithItsProblem() {
        fun problem(text: String) = assertIs<BadMqttAddress.BadPort>(refused(text), text).problem
        assertEquals(PortProblem.Zero, problem("mqtt://h:0"))
        assertEquals(PortProblem.AboveMax, problem("mqtt://h:65536"))
        assertEquals(PortProblem.AboveMax, problem("mqtts://h:99999999999999999999"))
        assertEquals(PortProblem.NotDecimal, problem("mqtt://h:"))
        assertEquals(PortProblem.NotDecimal, problem("mqtt://h:-1"))
        assertEquals(PortProblem.NotDecimal, problem("mqtt://h:+1883"))
        assertEquals(PortProblem.NotDecimal, problem("mqtt://h:abc"))
        assertEquals(PortProblem.NotDecimal, problem("mqtt://h: 1883"))
        assertEquals(PortProblem.NotDecimal, problem("mqtt://[::1]:"))
    }

    @Test
    fun anAddressWritesItselfWithoutTheTlsDetails() {
        assertEquals("mqtt://broker.example:1883", parsed("mqtt://broker.example").toString())
        assertEquals("mqtts://[::1]:8883", parsed("mqtts://[::1]").toString())
    }

    @Test
    fun theSameTextIsTheSameAddressAndTlsOfItsOwnIsAnotherOne() {
        assertEquals(parsed("mqtts://h:1"), parsed("MQTTS://h:1"))
        assertEquals(parsed("mqtts://h:1").hashCode(), parsed("mqtts://h:1").hashCode())
        assertNotEquals<MqttAddress>(parsed("mqtt://h:1"), parsed("mqtts://h:1"))
        val own = TlsConfig.Default.withApplicationProtocols(ApplicationProtocol("mqtt"))
        assertNotEquals(parsed("mqtts://h"), assertIs<MqttAddress.Secure>(parsed("mqtts://h")).withTls(own))
    }

    @Test
    fun aTextTheMachineMadeOfAnAddressParsesBack() {
        for (text in listOf("mqtt://h.example:1883", "mqtts://[::1]:8883", "mqtts://127.0.0.1:1")) {
            assertEquals(parsed(text), parsed(parsed(text).toString()))
        }
    }

    @Test
    fun theFailureHasTheKindOfACallThatWasWrong() {
        assertEquals(com.ditchoom.outcome.FailureKind.wrongCall, BadMqttAddress.NoHost.kind)
        assertTrue(Outcome.failed(BadAddress(BadMqttAddress.NoScheme)).fold({ false }, { it is MqttNotOpened }))
    }
}
