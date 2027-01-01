package smoke

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import kotlin.test.Test
import kotlin.test.assertEquals

// Runs on the JVM and, on a Mac or Linux, as a Kotlin/Native binary LINKED against the published klibs.
class PublishedApiTest {
    @Test
    fun theTypesComeFromThePublishedModules() {
        TopicName.of("sensors/7/temp")
        TopicFilter.of("sensors/+/temp")
        assertEquals(1, QoS.AtLeastOnce.level)
    }
}
