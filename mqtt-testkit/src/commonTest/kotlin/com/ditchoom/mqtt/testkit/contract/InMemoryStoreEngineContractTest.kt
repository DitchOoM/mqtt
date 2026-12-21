@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.InMemoryStoreEngine
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import com.ditchoom.sansio.testkit.LiveBuffers

/** The in-memory engine, which never pushes back. */
class InMemoryStoreEngineContractTest :
    StoreEngineContract(MqttStoreEngineFactory { settler -> InMemoryStoreEngine(settler, LiveBuffers()) })

/** The in-memory engine with a small pass: it answers Append.Full, so the backpressure rule is exercised. */
class InMemoryStoreEngineWithBackpressureContractTest :
    StoreEngineContract(MqttStoreEngineFactory { settler -> InMemoryStoreEngine(settler, LiveBuffers(), maxPerPass = 3) })
