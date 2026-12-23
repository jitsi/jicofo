/*
 * Copyright @ 2018 - present 8x8, Inc.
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

import org.jitsi.jicofo.JicofoConfig
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.createLogger
import org.jitsi.jicofo.bridge.BridgeConfig.Companion.config as config

/**
 * Represents an algorithm for bridge selection.
 */
abstract class BridgeSelectionStrategy {
    private val logger: Logger = createLogger()

    /**
     * Selects a bridge to be used for a new participant in a conference.
     *
     * @param bridges the list of bridges to select from.
     * @param conferenceBridges the bridges already in use by the conference
     * for which for which a bridge is to be selected.
     * @param participantRegion the region of the participant for which
     * a bridge is to be selected.
     * @return the selected bridge, or `null` if no bridge is
     * available.
     */
    open fun select(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        allowMultiBridge: Boolean
    ): Bridge? {
        logRateLimitedBridges(conferenceBridges)
        return doSelectAndLog(bridges, conferenceBridges, participantProperties, allowMultiBridge)?.also {
            countRegionMismatch(it, participantProperties.region)
        }
    }

    private fun doSelectAndLog(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        allowMultiBridge: Boolean
    ): Bridge? {
        return if (conferenceBridges.isEmpty()) {
            val bridge = doSelect(bridges, conferenceBridges, participantProperties)
            if (bridge != null) {
                logger.info(
                    "Selected initial bridge $bridge with reported stress=${bridge.lastReportedStressLevel} " +
                        "for participantProperties=$participantProperties"
                )
            } else {
                logger.warn(
                    "Failed to select initial bridge for participantProperties=$participantProperties"
                )
            }
            bridge
        } else {
            val existingBridge = conferenceBridges.keys.first()
            if (!allowMultiBridge || existingBridge.relayId == null) {
                logger.info("Existing bridge does not have a relay, will not consider other bridges.")
                return existingBridge
            }
            val bridge = doSelect(bridges, conferenceBridges, participantProperties)
            if (bridge != null) {
                logger.info(
                    "Selected bridge $bridge with stress=${bridge.lastReportedStressLevel} " +
                        "for participantProperties=$participantProperties"
                )
            } else {
                logger.warn("Failed to select bridge for participantProperties=$participantProperties")
            }
            bridge
        }
    }

    /**
     * Finds the least loaded bridge in the participant's region that is not
     * overloaded and that is already handling the conference.
     *
     * @param bridges the list of operational bridges, ordered by load.
     * @param conferenceBridges the set of bridges that are already used in the conference.
     * @param desiredRegion the selection strategy's desired region.  Depending on the policy this
     *  may or may not be the same as the participant's region.
     *
     * @return a bridge that is not loaded and that
     * is already in the conference and that is in the participant region, if one
     * exists, or null
     */
    fun notLoadedAlreadyInConferenceInRegion(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        desiredRegion: String?
    ): Bridge? {
        val result = bridges
            .filterNot { it.isOverloaded(conferenceBridges) }
            .intersect(conferenceBridges.keys)
            .firstOrNull { desiredRegion != null && it.region.equals(desiredRegion) }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties, desiredRegion)
        }
        return result
    }

    fun notLoadedAlreadyInConferenceInRegionGroup(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        desiredRegion: String?
    ): Bridge? {
        val regionGroup = config.getRegionGroup(desiredRegion)
        val result = bridges
            .filterNot { it.isOverloaded(conferenceBridges) }
            .intersect(conferenceBridges.keys)
            .firstOrNull { regionGroup.contains(it.region) }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties, desiredRegion)
        }
        return result
    }

    private fun logSelection(
        bridge: Bridge,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        desiredRegion: String? = null
    ) {
        val method = Thread.currentThread().stackTrace[2].methodName
        logger.debug {
            "Bridge selected: method=$method, desiredRegion=$desiredRegion, " +
                "participantProperties=$participantProperties, bridge=$bridge, " +
                "conference_bridges=${conferenceBridges.keys.joinToString()}"
        }
    }

    /**
     * Finds the least loaded bridge in the desired region that is not
     * overloaded.
     *
     * @param bridges the list of operational bridges, ordered by load.
     * @param desiredRegion the selection strategy's desired region.  Depending on the policy this
     *  may or may not be the same as the participant's region.
     *
     * @return a bridge that is not loaded and that is in the participant region, if one exists, or null
     */
    fun notLoadedInRegion(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        desiredRegion: String?
    ): Bridge? {
        val result = bridges
            .filterNot { it.isOverloaded(conferenceBridges) }
            .firstOrNull { desiredRegion != null && it.region.equals(desiredRegion) }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties, desiredRegion)
        }
        return result
    }

    fun notLoadedInRegionGroup(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        desiredRegion: String?
    ): Bridge? {
        val regionGroup = config.getRegionGroup(desiredRegion)
        val result = bridges
            .filterNot { it.isOverloaded(conferenceBridges) }
            .firstOrNull { regionGroup.contains(it.region) }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties, desiredRegion)
        }
        return result
    }

    fun notLoaded(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties
    ): Bridge? {
        val result = bridges.firstOrNull { !it.isOverloaded }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties)
        }
        return result
    }

    /**
     * Finds the least loaded conference bridge in the desired region that
     * is already handling the conference.
     *
     * @param bridges the list of operational bridges, ordered by load.
     * @param conferenceBridges the set of bridges that are already used in the conference.
     * @param desiredRegion the selection strategy's desired region.  Depending on the policy this
     *  may or may not be the same as the participant's region.
     *
     * @return the least loaded bridge that is already
     * in the conference and that is in the participant region, if it exists, or null
     */
    fun leastLoadedAlreadyInConferenceInRegion(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        desiredRegion: String?
    ): Bridge? {
        val result = bridges
            .intersect(conferenceBridges.keys)
            .firstOrNull { desiredRegion != null && it.region.equals(desiredRegion) }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties, desiredRegion)
        }
        return result
    }

    fun leastLoadedNotMaxedAlreadyInConference(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties
    ): Bridge? {
        val result = bridges
            .intersect(conferenceBridges.keys)
            .firstOrNull { !it.hasMaxParticipantsInConference(conferenceBridges) }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties)
        }
        return result
    }

    /**
     * Finds the least loaded bridge in a desired region.
     *
     * @param bridges the list of operational bridges, ordered by load.
     * @param desiredRegion the selection strategy's desired region.  Depending on the policy this
     *  may or may not be the same as the participant's region.
     *
     * @return the least loaded bridge in the participant's region, if it exists, or null.
     */
    fun leastLoadedInRegion(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties,
        desiredRegion: String?
    ): Bridge? {
        val result = bridges
            .firstOrNull { desiredRegion != null && it.region.equals(desiredRegion) }
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties, desiredRegion)
        }
        return result
    }

    /**
     * Finds the least loaded non overloaded bridge that is already handling the conference.
     *
     * @param bridges the list of operational bridges, ordered by load.
     * @param conferenceBridges the set of bridges that are already used in the
     * conference.
     *
     * @return the least loaded bridge that is already in the conference, if it exists, or null
     */
    fun notLoadedAlreadyInConference(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties
    ): Bridge? {
        val result = bridges
            .filterNot { it.isOverloaded(conferenceBridges) }
            .intersect(conferenceBridges.keys)
            .firstOrNull()
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties)
        }
        return result
    }

    /**
     * Finds the least loaded bridge.
     *
     * @param bridges the list of operational bridges, ordered by load.
     *
     * @return the least loaded bridge, if it exists, or null.
     */
    fun leastLoaded(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties
    ): Bridge? {
        val result = bridges.firstOrNull()
        if (result != null) {
            logSelection(result, conferenceBridges, participantProperties)
        }
        return result
    }

    /**
     * Selects a bridge to be used for a new participant in a conference.
     *
     * @param bridges the list of bridges to select from.
     * @param conferenceBridges the list of bridges currently used by the
     * conference.
     * @param participantRegion the region of the participant for which a
     * bridge is to be selected.
     * @return the selected bridge, or `null` if no bridge is
     * available.
     */
    abstract fun doSelect(
        bridges: List<Bridge>,
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>,
        participantProperties: ParticipantProperties
    ): Bridge?

    /**
     * Checks whether a [Bridge] should be considered overloaded for a
     * particular conference.
     * @param bridge the bridge
     * @param conferenceBridges the bridges in the conference
     * @return `true` if the bridge should be considered overloaded.
     */
    private fun Bridge.isOverloaded(conferenceBridges: Map<Bridge, ConferenceBridgeProperties>): Boolean =
        isOverloaded ||
            hasMaxParticipantsInConference(conferenceBridges) ||
            hasMaxRecentParticipantsInConference(conferenceBridges)

    private fun Bridge.hasMaxParticipantsInConference(
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>
    ): Boolean = config.maxBridgeParticipants > 0 &&
        conferenceBridges.containsKey(this) &&
        conferenceBridges[this]!!.participantCount >= config.maxBridgeParticipants

    /**
     * Whether the conference has recently added too many endpoints to this bridge, i.e. it is growing on this bridge
     * faster than the bridge's stress reports can keep up with. Note that this is specific to the conference, and does
     * not affect the way the bridge is treated for other conferences.
     */
    private fun Bridge.hasMaxRecentParticipantsInConference(
        conferenceBridges: Map<Bridge, ConferenceBridgeProperties>
    ): Boolean = config.maxBridgeParticipantsPerInterval > 0 &&
        (conferenceBridges[this]?.recentlyAddedParticipantCount ?: 0) >=
        config.maxBridgeParticipantsPerInterval

    /**
     * Log (and count) the bridges on which the conference has hit the [config.maxBridgeParticipantsPerInterval] limit.
     * This is only for visibility, the limit itself is enforced in [hasMaxRecentParticipantsInConference].
     */
    private fun logRateLimitedBridges(conferenceBridges: Map<Bridge, ConferenceBridgeProperties>) {
        if (config.maxBridgeParticipantsPerInterval <= 0) return
        val rateLimited = conferenceBridges.filterValues {
            it.recentlyAddedParticipantCount >= config.maxBridgeParticipantsPerInterval
        }
        if (rateLimited.isNotEmpty()) {
            BridgeMetrics.rateLimited.inc()
            logger.info(
                "The conference has recently added too many endpoints to these bridges, they will not be used for " +
                    "this participant: " +
                    rateLimited.entries.joinToString {
                        "${it.key}=${it.value.recentlyAddedParticipantCount}"
                    }
            )
        }
    }

    /**
     * Count the selection of a bridge in a region different from the participant's region. A bridge in another region
     * of the participant's region group counts in [BridgeMetrics.selectedOtherRegionInGroup], and a bridge outside the
     * region group counts in [BridgeMetrics.selectedOutsideRegionGroup]. A participant or a bridge with no region is
     * not counted.
     */
    private fun countRegionMismatch(bridge: Bridge, participantRegion: String?) {
        if (participantRegion == null) return
        val bridgeRegion = bridge.region ?: return
        if (participantRegion == bridgeRegion) return

        val labels = listOf(participantRegionLabel(participantRegion), bridgeRegion)
        if (config.getRegionGroup(participantRegion).contains(bridgeRegion)) {
            BridgeMetrics.selectedOtherRegionInGroup.inc(labels)
        } else {
            BridgeMetrics.selectedOutsideRegionGroup.inc(labels)
        }
    }

    companion object {
        /** The label for a participant region that jicofo does not know. */
        const val OTHER_REGION = "other"

        /**
         * The participant's region comes from the client, so use it as a metric label only if it is a region that
         * jicofo knows: a region in the configured region groups, the local region, or a region that a bridge reported
         * (also when that bridge is gone). Otherwise, use [OTHER_REGION]. This keeps the number of time series bounded.
         */
        internal fun participantRegionLabel(participantRegion: String): String =
            if (participantRegion in config.regionGroups ||
                participantRegion == JicofoConfig.config.localRegion() ||
                Bridge.isReportedRegion(participantRegion)
            ) {
                participantRegion
            } else {
                OTHER_REGION
            }
    }
}
