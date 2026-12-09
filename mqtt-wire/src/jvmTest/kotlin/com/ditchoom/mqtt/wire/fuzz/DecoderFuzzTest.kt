package com.ditchoom.mqtt.wire.fuzz

import com.code_intelligence.jazzer.junit.FuzzTest

/**
 * Coverage-guided (libFuzzer through jazzer-junit) fuzzing of the generated decoders the client uses; the targets are in
 * [DecoderTargets]. Opt-in: `-PfuzzTests` replays each target's seed corpus and every committed `crash-*` input
 * (src/jvmTest/resources/.../DecoderFuzzTestInputs/<target>), and `JAZZER_FUZZ=1` fuzzes for [FuzzTest.maxDuration] or
 * until a crash, which is written into that directory to be committed as a regression input after triage.
 *   JAZZER_FUZZ=1 ./gradlew :mqtt-wire:jvmTest -PfuzzTests --tests '*DecoderFuzzTest'
 */
class DecoderFuzzTest {
    @FuzzTest(maxDuration = "2m")
    fun v5ConnAck(data: ByteArray) = DecoderTargets.v5ConnAck(data)

    @FuzzTest(maxDuration = "2m")
    fun v5Publish(data: ByteArray) = DecoderTargets.v5Publish(data)

    @FuzzTest(maxDuration = "2m")
    fun v5PubAckFamily(data: ByteArray) = DecoderTargets.v5PubAckFamily(data)

    @FuzzTest(maxDuration = "2m")
    fun v5SubAck(data: ByteArray) = DecoderTargets.v5SubAck(data)

    @FuzzTest(maxDuration = "2m")
    fun v5UnsubAck(data: ByteArray) = DecoderTargets.v5UnsubAck(data)

    @FuzzTest(maxDuration = "2m")
    fun v5PingResp(data: ByteArray) = DecoderTargets.v5PingResp(data)

    @FuzzTest(maxDuration = "2m")
    fun v5Disconnect(data: ByteArray) = DecoderTargets.v5Disconnect(data)

    @FuzzTest(maxDuration = "2m")
    fun v5Auth(data: ByteArray) = DecoderTargets.v5Auth(data)

    @FuzzTest(maxDuration = "2m")
    fun v311ConnAck(data: ByteArray) = DecoderTargets.v311ConnAck(data)

    @FuzzTest(maxDuration = "2m")
    fun v311Publish(data: ByteArray) = DecoderTargets.v311Publish(data)

    @FuzzTest(maxDuration = "2m")
    fun v311Acks(data: ByteArray) = DecoderTargets.v311Acks(data)

    @FuzzTest(maxDuration = "2m")
    fun v311SubAck(data: ByteArray) = DecoderTargets.v311SubAck(data)

    @FuzzTest(maxDuration = "2m")
    fun v311PingResp(data: ByteArray) = DecoderTargets.v311PingResp(data)
}
