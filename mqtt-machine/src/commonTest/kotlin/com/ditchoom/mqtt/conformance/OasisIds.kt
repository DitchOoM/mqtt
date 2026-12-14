package com.ditchoom.mqtt.conformance

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.SourceId

private fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""

/**
 * One normative statement of an OASIS specification, by the id the specification itself gives it: MQTT 3.1.1 and 5.0
 * number every "MUST" in their conformance appendix (`MQTT-2.2.3-1`). [spec] is the suite: each specification has its
 * own pinned list and ledger.
 */
internal class Oasis(
    spec: String,
    val statement: String,
) : SourceId(spec, "Oasis(${quoted(spec)}, ${quoted(statement)})"),
    CaseId.External

/**
 * One of our own rows for a rule of an OASIS specification: the [statement] (or clause) it checks and a [rule] naming
 * the row. Never pinned: a statement is covered by one or more of these through the ledger's `inRows`.
 */
internal class OasisClause(
    spec: String,
    val clause: String,
    val rule: String,
) : SourceId(spec, "OasisClause(${quoted(spec)}, ${quoted(clause)}, ${quoted(rule)})")
