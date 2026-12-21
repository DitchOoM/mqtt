package com.ditchoom.mqtt

import com.ditchoom.buffer.ReadBuffer

/** An optional string property: [Absent], or [Present] with its text. Absent and empty differ on the wire. */
sealed interface TextProperty {
    object Absent : TextProperty {
        override fun toString(): String = "Absent"
    }

    class Present(
        val text: String,
    ) : TextProperty {
        override fun toString(): String = "Present($text)"
    }
}

/** An optional binary property: [Absent], or [Present] with bytes the codec never moves. */
sealed interface BinaryProperty {
    object Absent : BinaryProperty {
        override fun toString(): String = "Absent"
    }

    class Present(
        val bytes: ReadBuffer,
    ) : BinaryProperty {
        override fun toString(): String = "Present(${bytes.remaining()} B)"
    }
}
