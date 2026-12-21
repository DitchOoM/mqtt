package com.ditchoom.mqtt.client

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files

/**
 * Compiles a Kotlin snippet against this test's own classpath, to prove a line does NOT compile. The point of a typed
 * leniency is that tolerating a security rule cannot be written; a negative compile cannot be a normal test, so this
 * runs the compiler. [Result.Compiled] means the snippet was accepted.
 */
object CompileProbe {
    sealed interface Result {
        object Compiled : Result

        class Refused(
            val messages: String,
        ) : Result
    }

    fun compile(source: String): Result {
        val dir = Files.createTempDirectory("compile-probe")
        try {
            val file = dir.resolve("Probe.kt")
            Files.writeString(file, source)
            val out = ByteArrayOutputStream()
            val code =
                K2JVMCompiler().exec(
                    PrintStream(out),
                    "-no-stdlib",
                    "-no-reflect",
                    "-nowarn",
                    "-opt-in=com.ditchoom.sansio.ExperimentalSansIoApi",
                    "-cp",
                    System.getProperty("java.class.path"),
                    "-d",
                    dir.resolve("out").toString(),
                    file.toString(),
                )
            return if (code == ExitCode.OK) Result.Compiled else Result.Refused(out.toString())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
