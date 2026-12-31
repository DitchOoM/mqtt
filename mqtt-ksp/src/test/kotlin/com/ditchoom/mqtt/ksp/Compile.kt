package com.ditchoom.mqtt.ksp

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspSourcesDir
import com.tschuchort.compiletesting.useKsp2
import java.io.File

/** Messages and codecs the examples use. The codecs are stubs: the code under test only calls them. */
internal const val MODEL =
    """
package sample

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.codec.annotations.UseCodec

abstract class Stub<T> : Codec<T> {
    override val wireSize: WireSize = WireSize.exact(4.bytes)
    override fun wireSize(value: T, context: EncodeContext): WireSize = wireSize
    override fun decode(buffer: ReadBuffer, context: DecodeContext): T = error("not run")
    override fun encode(buffer: WriteBuffer, value: T, context: EncodeContext) = Unit
}

@JvmInline value class SensorId(val raw: Int)
@JvmInline value class BuildingId(val raw: Int)
data class Place(val building: BuildingId, val sensor: SensorId)
data class Named(val name: String)

@UseCodec(ReadingCodec::class) data class Reading(val celsius: Float)
@UseCodec(BatteryCodec::class) data class Battery(val percent: Int)
@UseCodec(AlertCodec::class) data class Alert(val text: String)
@UseCodec(CalibrationCodec::class) data class Calibration(val offset: Float)
sealed interface CalibrateReply
object NoSuchSensor : CalibrateReply
object CalibrationCodec : Stub<Calibration>()
object CalibrateReplyCodec : Stub<CalibrateReply>()
object ReadingCodec : Stub<Reading>()
object BatteryCodec : Stub<Battery>()
object AlertCodec : Stub<Alert>()
"""

internal class Compiled(
    val result: JvmCompilationResult,
    val generated: String,
)

internal fun compile(vararg sources: Pair<String, String>): Compiled {
    val compilation =
        KotlinCompilation().apply {
            this.sources =
                listOf(SourceFile.kotlin("Model.kt", MODEL.trimIndent())) + sources.map { (n, s) -> SourceFile.kotlin(n, s.trimIndent()) }
            inheritClassPath = true
            jvmTarget = "17"
            messageOutputStream = System.out
            useKsp2()
            configureKsp { symbolProcessorProviders += MqttProcessorProvider() }
        }
    val result = compilation.compile()
    val text =
        compilation.kspSourcesDir
            .walkTopDown()
            .filter(
                File::isFile,
            ).filter { it.extension == "kt" }
            .joinToString("\n") { it.readText() }
    return Compiled(result, text)
}

internal val OK = KotlinCompilation.ExitCode.OK
internal val COMPILATION_ERROR = KotlinCompilation.ExitCode.COMPILATION_ERROR
