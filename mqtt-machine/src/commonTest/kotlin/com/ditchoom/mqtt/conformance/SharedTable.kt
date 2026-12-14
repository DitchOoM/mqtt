package com.ditchoom.mqtt.conformance

import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.WorkMeter

/**
 * What a client routes a PUBLISH by (5.0 section 4.8.2): a shared subscription `$share/{ShareName}/{filter}` matches by the
 * filter after the share name, and a filter that is not shared is matched whole. A row is a filter and a topic name split
 * by 0xFF; the line is `Shared(isShared, matches)`.
 */
internal class Mqtt5SharedTable : ConformanceTable<Events>("mqtt5-shared") {
    override val workBudget get() = WorkBudget(base = 64, perByte = 40)

    private fun hex(text: String) = text.encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun row(
        statement: String,
        rule: String,
        filter: String,
        name: String,
        shared: Boolean,
        matches: Boolean,
    ) = row(
        OasisClause(MQTT_5, statement, "$rule: '$filter' on '$name'"),
        packet(hex(filter) + "ff" + hex(name)),
        "Shared($shared, $matches)",
    )

    override val cases: List<Case<Events>> =
        listOf(
            row("MQTT-4.8.2-1", "a shared filter matches by what follows the share name", "\$share/g/a/b", "a/b", true, true),
            row("MQTT-4.8.2-1", "a shared filter does not match another topic", "\$share/g/a/b", "a/c", true, false),
            row("MQTT-4.8.2-1", "a shared filter is not matched on its own text", "\$share/g/a/b", "\$share/g/a/b", true, false),
            row("MQTT-4.8.2-1", "a wildcard after the share name", "\$share/g/a/+", "a/x", true, true),
            row("MQTT-4.8.2-1", "a multi-level wildcard after the share name", "\$share/g/#", "a/b/c", true, true),
            row("MQTT-4.7.2-1", "a wildcard after the share name does not match a dollar topic", "\$share/g/#", "\$SYS/x", true, false),
            row("MQTT-4.8.2-1", "the share name is any group", "\$share/other/a", "a", true, true),
            row("MQTT-4.8.2-1", "a filter without the dollar is not shared", "share/g/a", "share/g/a", false, true),
            row("MQTT-4.8.2-1", "a filter without the dollar does not match its tail", "share/g/a", "a", false, false),
            row("MQTT-4.8.2-1", "the prefix alone, no filter after the group, is matched whole", "\$share/g", "\$share/g", true, true),
        )

    override fun observe(
        case: Case<Events>,
        steps: List<Step>,
    ): Events {
        val all = ArrayList<Byte>()
        for (step in steps) {
            if (step !is Step.Peer) continue
            WorkMeter.charge(step.bytes.remaining().toLong())
            val p = step.bytes.position()
            for (i in 0 until step.bytes.remaining()) all += step.bytes.get(p + i)
        }
        val cut = all.indexOf(0xFF.toByte())
        val filter = TopicFilter.of(all.subList(0, cut).toByteArray().decodeToString())
        val name = TopicName.of(all.subList(cut + 1, all.size).toByteArray().decodeToString())
        return Events("Shared(${filter.isShared}, ${filter.withoutShare().matches(name)})")
    }
}
