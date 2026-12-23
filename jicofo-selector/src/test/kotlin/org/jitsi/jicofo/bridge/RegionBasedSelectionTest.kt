/*
 * Copyright @ 2022 - present 8x8, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jitsi.jicofo.bridge

import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.jitsi.config.withNewConfig
import org.jitsi.jicofo.bridge.Regions.ApSouth
import org.jitsi.jicofo.bridge.Regions.EuCentral
import org.jitsi.jicofo.bridge.Regions.EuWest
import org.jitsi.jicofo.bridge.Regions.UsEast
import org.jitsi.jicofo.bridge.Regions.UsWest
import org.jitsi.jicofo.bridge.StressLevels.High
import org.jitsi.jicofo.bridge.StressLevels.Low
import org.jitsi.jicofo.bridge.StressLevels.Medium
import org.jitsi.metrics.CounterMetric
import org.jxmpp.jid.impl.JidCreate

class RegionBasedSelectionTest : ShouldSpec() {
    override fun isolationMode(): IsolationMode = IsolationMode.InstancePerLeaf

    private val bridges = createBridges()
    private val bridgesList = bridges.values.flatMap { it.values }
    private fun BridgeSelectionStrategy.select(
        bridges: List<Bridge> = bridgesList,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties> = emptyMap(),
        participantRegion: Regions? = null
    ) = select(bridges, conferenceBridges, ParticipantProperties(participantRegion?.region), true)

    init {
        context("Without region groups") {
            withNewConfig(MAX_BP_CONFIG) {
                BridgeConfig.config.maxBridgeParticipants shouldBe MAX_BP

                with(RegionBasedBridgeSelectionStrategy()) {
                    context("In a single region") {
                        select()!!.correctedStress shouldBe Low.stress
                        select(participantRegion = ApSouth) shouldBe bridges[ApSouth][Low]
                        select(
                            participantRegion = ApSouth,
                            conferenceBridges = mapOf(bridges[ApSouth][Medium] to ConferenceBridgeProperties(1))
                        ) shouldBe bridges[ApSouth][Medium]
                        select(
                            participantRegion = ApSouth,
                            conferenceBridges = mapOf(bridges[ApSouth][Medium] to ConferenceBridgeProperties(MAX_BP))
                        ) shouldBe bridges[ApSouth][Low]
                        select(
                            participantRegion = ApSouth,
                            conferenceBridges = mapOf(bridges[ApSouth][Low] to ConferenceBridgeProperties(MAX_BP))
                        ) shouldBe bridges[ApSouth][Medium]
                        select(
                            participantRegion = ApSouth,
                            conferenceBridges = mapOf(
                                bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                                bridges[ApSouth][Medium] to ConferenceBridgeProperties(1)
                            )
                        ) shouldBe bridges[ApSouth][Low]
                        select(
                            conferenceBridges = mapOf(
                                bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                                bridges[ApSouth][Medium] to ConferenceBridgeProperties(1)
                            )
                        ) shouldBe bridges[ApSouth][Low]
                    }
                    context("In multiple regions") {
                        select(
                            conferenceBridges = mapOf(
                                bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                                bridges[EuWest][Medium] to ConferenceBridgeProperties(1),
                                bridges[EuWest][High] to ConferenceBridgeProperties(1)
                            )
                        ) shouldBe bridges[ApSouth][Low]
                        select(
                            participantRegion = EuWest,
                            conferenceBridges = mapOf(
                                bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                                bridges[EuWest][Medium] to ConferenceBridgeProperties(1),
                                bridges[EuWest][High] to ConferenceBridgeProperties(1)
                            )
                        ) shouldBe bridges[EuWest][Medium]
                        select(
                            participantRegion = EuCentral,
                            conferenceBridges = mapOf(
                                bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                                bridges[EuWest][Medium] to ConferenceBridgeProperties(1),
                                bridges[EuWest][High] to ConferenceBridgeProperties(1)
                            )
                        ) shouldBe bridges[EuCentral][Low]
                        select(
                            participantRegion = EuCentral,
                            conferenceBridges = mapOf(
                                bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                                bridges[EuWest][Medium] to ConferenceBridgeProperties(1),
                                bridges[EuWest][High] to ConferenceBridgeProperties(1),
                                bridges[EuCentral][Low] to ConferenceBridgeProperties(MAX_BP)
                            )
                        ) shouldBe bridges[EuCentral][Medium]
                    }
                }
            }
        }
        context("With region groups") {
            withNewConfig(regionGroupsConfig) {
                BridgeConfig.config.maxBridgeParticipants shouldBe MAX_BP

                with(RegionBasedBridgeSelectionStrategy()) {
                    select(participantRegion = ApSouth) shouldBe bridges[ApSouth][Low]
                    select(participantRegion = EuWest) shouldBe bridges[EuWest][Low]

                    // When there are no bridges available in the region, regions in the group should be preferred
                    select(
                        participantRegion = EuWest,
                        bridges = bridgesList.filterNot { it.region == EuWest.region }
                    ) shouldBe bridges[EuCentral][Low]
                    select(
                        participantRegion = EuWest,
                        bridges = bridgesList.filterNot { it.region == EuWest.region },
                        conferenceBridges = mapOf(
                            bridges[UsEast][Low] to ConferenceBridgeProperties(1)
                        )
                    ) shouldBe bridges[EuCentral][Low]

                    select(
                        participantRegion = EuCentral,
                        conferenceBridges = mapOf(
                            bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                            bridges[EuWest][Medium] to ConferenceBridgeProperties(1),
                            bridges[EuWest][High] to ConferenceBridgeProperties(1),
                            bridges[EuCentral][Low] to ConferenceBridgeProperties(MAX_BP)
                        )
                    ) shouldBe bridges[EuWest][Medium]
                    select(
                        participantRegion = UsEast,
                        conferenceBridges = mapOf(
                            bridges[ApSouth][Low] to ConferenceBridgeProperties(2),
                            bridges[EuWest][Medium] to ConferenceBridgeProperties(1),
                            bridges[EuWest][High] to ConferenceBridgeProperties(1),
                            bridges[EuCentral][Low] to ConferenceBridgeProperties(MAX_BP)
                        )
                    ) shouldBe bridges[UsEast][Low]
                    context("Initial selection in the local region group, but not in the local region") {
                        select(participantRegion = UsWest, conferenceBridges = emptyMap()) shouldBe bridges[UsEast][Low]
                    }
                }
            }
        }
        context("Metrics for a bridge outside the participant's region") {
            withNewConfig(regionGroupsConfig) {
                with(RegionBasedBridgeSelectionStrategy()) {
                    should("count a bridge in another region of the region group") {
                        val inGroup = MetricDelta(BridgeMetrics.selectedOtherRegionInGroup, UsWest, UsEast.region)
                        val outside = MetricDelta(BridgeMetrics.selectedOutsideRegionGroup, UsWest, UsEast.region)
                        select(
                            participantRegion = UsWest,
                            bridges = bridgesList.filterNot { it.region == UsWest.region }
                        ) shouldBe bridges[UsEast][Low]
                        inGroup.delta() shouldBe 1
                        outside.delta() shouldBe 0
                    }
                    should("count a bridge outside the region group") {
                        val inGroup = MetricDelta(BridgeMetrics.selectedOtherRegionInGroup, UsWest, EuWest.region)
                        val outside = MetricDelta(BridgeMetrics.selectedOutsideRegionGroup, UsWest, EuWest.region)
                        select(participantRegion = UsWest, bridges = listOf(bridges[EuWest][Low])) shouldBe
                            bridges[EuWest][Low]
                        inGroup.delta() shouldBe 0
                        outside.delta() shouldBe 1
                    }
                    should("count a bridge that the conference already uses") {
                        val outside = MetricDelta(BridgeMetrics.selectedOutsideRegionGroup, UsWest, EuWest.region)
                        val conferenceBridges = mapOf(bridges[EuWest][Low] to ConferenceBridgeProperties(1))
                        // With multiple bridges allowed.
                        select(
                            listOf(bridges[EuWest][Low]),
                            conferenceBridges,
                            ParticipantProperties(UsWest.region),
                            true
                        )
                            .shouldBe(bridges[EuWest][Low])
                        // With a single bridge, the strategy keeps the existing bridge.
                        select(
                            bridgesList,
                            conferenceBridges,
                            ParticipantProperties(UsWest.region),
                            false
                        ) shouldBe bridges[EuWest][Low]
                        outside.delta() shouldBe 2
                    }
                    should("use the label 'other' for a region that jicofo does not know") {
                        val other = MetricDelta(
                            BridgeMetrics.selectedOutsideRegionGroup,
                            BridgeSelectionStrategy.OTHER_REGION,
                            EuWest.region
                        )
                        // ApSouth is not in a region group, it is not the local region, and no bridge reported it.
                        select(participantRegion = ApSouth, bridges = listOf(bridges[EuWest][Low]))
                        select(bridges[EuWest][Low], "made-up-region")
                        other.delta() shouldBe 2
                    }
                    should("not count a bridge in the participant's region, or a participant with no region") {
                        val labels = Regions.values().map { it.region } + BridgeSelectionStrategy.OTHER_REGION
                        val all = labels.flatMap { p ->
                            Regions.values().flatMap { b ->
                                listOf(
                                    MetricDelta(BridgeMetrics.selectedOtherRegionInGroup, p, b.region),
                                    MetricDelta(BridgeMetrics.selectedOutsideRegionGroup, p, b.region)
                                )
                            }
                        }
                        select(participantRegion = EuWest) shouldBe bridges[EuWest][Low]
                        select(participantRegion = null, bridges = listOf(bridges[EuWest][Low]))
                        all.sumOf { it.delta() } shouldBe 0
                    }
                }
            }
            withNewConfig(visitorConfig) {
                should("count one selection with VisitorSelectionStrategy") {
                    val outside = MetricDelta(BridgeMetrics.selectedOutsideRegionGroup, UsWest, EuWest.region)
                    VisitorSelectionStrategy().select(
                        listOf(bridges[EuWest][Low]),
                        emptyMap(),
                        ParticipantProperties(UsWest.region, visitor = true),
                        true
                    ) shouldBe bridges[EuWest][Low]
                    outside.delta() shouldBe 1
                }
            }
        }
        context("The label of the participant region") {
            withNewConfig(regionGroupsConfig) {
                should("keep the regions of the region groups") {
                    BridgeSelectionStrategy.participantRegionLabel(UsWest.region) shouldBe UsWest.region
                    BridgeSelectionStrategy.participantRegionLabel(EuCentral.region) shouldBe EuCentral.region
                }
                should("keep a region that a bridge reported, also after the bridge is gone") {
                    val region = "region-reported-by-a-bridge"
                    BridgeSelectionStrategy.participantRegionLabel(region) shouldBe BridgeSelectionStrategy.OTHER_REGION
                    Bridge(JidCreate.from("bridge")).setStats(region = region)
                    BridgeSelectionStrategy.participantRegionLabel(region) shouldBe region
                }
                should("replace any other region") {
                    BridgeSelectionStrategy.participantRegionLabel(ApSouth.region) shouldBe
                        BridgeSelectionStrategy.OTHER_REGION
                    BridgeSelectionStrategy.participantRegionLabel("x".repeat(1000)) shouldBe
                        BridgeSelectionStrategy.OTHER_REGION
                }
            }
            withNewConfig("jicofo.local-region = ${ApSouth.region}") {
                should("keep the local region") {
                    BridgeSelectionStrategy.participantRegionLabel(ApSouth.region) shouldBe ApSouth.region
                }
            }
        }
    }

    private fun BridgeSelectionStrategy.select(bridge: Bridge, participantRegion: String) =
        select(listOf(bridge), emptyMap(), ParticipantProperties(participantRegion), true)
}

/** Reads the change of a labeled counter since this object was created. */
private class MetricDelta(
    private val metric: CounterMetric,
    private val labels: List<String>
) {
    constructor(metric: CounterMetric, participantRegion: Regions, bridgeRegion: String) :
        this(metric, listOf(participantRegion.region, bridgeRegion))
    constructor(metric: CounterMetric, participantRegion: String, bridgeRegion: String) :
        this(metric, listOf(participantRegion, bridgeRegion))

    private val start = metric.get(labels)
    fun delta() = metric.get(labels) - start
}

private const val MAX_BP = 10
const val MAX_BP_CONFIG = "jicofo.bridge.max-bridge-participants=$MAX_BP"
val regionGroupsConfig = """
    jicofo.local-region = ${UsEast.region}
    jicofo.bridge.selection-strategy=RegionBasedBridgeSelectionStrategy
    jicofo.bridge.region-groups = [
       [ "${UsEast.region}", "${UsWest.region}" ],
       [ "${EuCentral.region}", "${EuWest.region}" ],
    ]
    $MAX_BP_CONFIG
""".trimIndent()

private val visitorConfig = """
    $regionGroupsConfig
    jicofo.bridge.selection-strategy=VisitorSelectionStrategy
    jicofo.bridge.visitor-selection-strategy=RegionBasedBridgeSelectionStrategy
    jicofo.bridge.participant-selection-strategy=RegionBasedBridgeSelectionStrategy
""".trimIndent()

private fun mockBridge(r: Regions, s: StressLevels) = mockk<Bridge> {
    every { region } returns r.region
    every { correctedStress } returns s.stress
    every { isOverloaded } returns (s == High)
    every { lastReportedStressLevel } returns s.stress
    every { relayId } returns "dummy"
    every { this@mockk.toString() } returns "MockBridge[region=$region, stress=$correctedStress]"
}

// Create a Low, Medium and High stress bridge in each region.
private fun createBridges() = RegionToBridgesMap(mutableMapOf()).apply {
    Regions.values().forEach { r ->
        put(r, StressToBridgeMap(StressLevels.values().associateWith { mockBridge(r, it) }))
    }
}

// Hide the "!!" here for convenience.
private class RegionToBridgesMap(
    private val m: MutableMap<Regions, StressToBridgeMap>
) : MutableMap<Regions, StressToBridgeMap> by m {
    override fun get(key: Regions): StressToBridgeMap = m[key]!!
}

// Hide the "!!" here for convenience.
private class StressToBridgeMap(private val m: Map<StressLevels, Bridge>) : Map<StressLevels, Bridge> by m {
    override fun get(key: StressLevels): Bridge = m[key]!!
}

private enum class Regions(val region: String) {
    ApSouth("ap-south"),
    EuCentral("eu-central"),
    EuWest("eu-west"),
    UsEast("us-east"),
    UsWest("us-west")
}

private enum class StressLevels(val stress: Double) {
    Low(0.0),
    Medium(0.3),
    High(0.9)
}
