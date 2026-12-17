/*
 * Jicofo, the Jitsi Conference Focus.
 *
 * Copyright @ 2015-Present 8x8, Inc.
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
package org.jitsi.jicofo.conference;

import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.*;
import kotlin.*;
import org.jetbrains.annotations.*;
import org.jitsi.jicofo.*;
import org.jitsi.jicofo.MediaType;
import org.jitsi.jicofo.auth.*;
import org.jitsi.jicofo.bridge.*;
import org.jitsi.jicofo.bridge.colibri.*;
import org.jitsi.jicofo.conference.source.*;
import org.jitsi.jicofo.conference.agent.*;
import org.jitsi.jicofo.conference.translation.*;
import org.jitsi.jicofo.metrics.IceRestartMetrics;
import org.jitsi.jicofo.util.*;
import org.jitsi.jicofo.util.TracingUtil;
import org.jitsi.jicofo.version.*;
import org.jitsi.jicofo.visitors.*;
import org.jitsi.jicofo.xmpp.*;
import org.jitsi.jicofo.xmpp.UtilKt;
import org.jitsi.jicofo.xmpp.jingle.JingleSession;
import org.jitsi.jicofo.xmpp.muc.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.jitsi.tracing.*;
import org.jitsi.utils.*;
import org.jitsi.utils.logging2.*;
import org.jitsi.utils.logging2.Logger;
import org.jitsi.xmpp.extensions.colibri2.*;
import org.jitsi.xmpp.extensions.jibri.*;
import org.jitsi.xmpp.extensions.jingle.*;

import org.jitsi.xmpp.extensions.jitsimeet.*;
import org.jitsi.jicofo.jibri.*;

import org.jitsi.xmpp.extensions.visitors.*;
import org.jivesoftware.smack.*;
import org.jivesoftware.smack.packet.*;
import org.jivesoftware.smack.tcp.*;
import org.jivesoftware.smackx.caps.*;
import org.jivesoftware.smackx.caps.packet.*;
import org.jxmpp.jid.*;

import javax.xml.namespace.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.logging.*;
import java.util.stream.*;

import static org.jitsi.jicofo.conference.ConferenceUtilKt.getVisitorMucJid;
import static org.jitsi.jicofo.xmpp.IqProcessingResult.*;
import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.jitsi.jicofo.xmpp.MuteIqHandlerKt.createMuteIq;

/**
 * Represents a Jitsi Meet conference. Manages the Jingle sessions with the
 * participants, as well as the COLIBRI session with the jitsi-videobridge
 * instances used for the conference.
 * <p/>
 * A note on synchronization: this class uses a lot of 'synchronized' blocks,
 * on 3 different objects {@link #participantLock}, {@code this} and {@code BridgeSession#octoParticipant}).
 * <p/>
 * This seems safe, but it is hard to maintain this way, and we should
 * re-factor to simplify.
 *
 * @author Pawel Domas
 * @author Boris Grozev
 */
public class JitsiMeetConferenceImpl
    implements JitsiMeetConference, XmppProvider.Listener
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Status used by participants when they are switching from a room to a breakout room.
     */
    private static final String BREAKOUT_SWITCHING_STATUS = "switch_room";

    /**
     * Name of MUC room that is hosting Jitsi Meet conference.
     */
    @NotNull
    private final EntityBareJid roomName;

    /**
     * {@link ConferenceListener} that will be notified
     * about conference events.
     */
    private final JitsiMeetConferenceImpl.ConferenceListener listener;

    @NotNull
    private final Logger logger;
    private final Tracer tracer = TracingGlobal.Companion.getSdk().getTracer("org.jitsi.jicofo.conference");

    /**
     * The instance of conference configuration.
     */
    @NotNull
    private final JitsiMeetConfig config;

    private final ChatRoomListener chatRoomListener = new ChatRoomListenerImpl();

    /**
     * Checks that the endpoints in this conference advertise the capabilities that the deployment requires, and
     * notifies the ones that do not.
     */
    private final ClientRequirementsHandler clientRequirementsHandler;

    /**
     * Conference room chat instance.
     */
    private volatile ChatRoom chatRoom;

    /**
     * The JID of the main room if this is a breakout room, and {@code null} otherwise.
     */
    @Nullable
    private EntityBareJid mainRoomJid = null;

    /**
     * Maps a visitor node ID (one of the values from {@link XmppConfig#getVisitors()}'s keys) to the {@link ChatRoom}
     * on that node.
     */
    private final Map<String, ChatRoom> visitorChatRooms = new ConcurrentHashMap<>();

    /**
     * Map of occupant JID to Participant.
     */
    private final Map<Jid, Participant> participants = new ConcurrentHashMap<>();

    /**
     * This lock is used to synchronise write access to {@link #participants}.
     */
    private final Object participantLock = new Object();

    /**
     * A stat number of conference participants with a visitor muc role.
     */
    private final RateLimitedStat visitorCount = new RateLimitedStat(VisitorsConfig.config.getNotificationInterval(),
        (numVisitors) -> {
            setConferenceProperty(
                ConferenceProperties.KEY_VISITOR_COUNT,
                Integer.toString(numVisitors));
            return null;
        });

    /**
     * The aggregated count of visitors' supported codecs
     */
    private final PreferenceAggregator visitorCodecs;

    /**
     * The {@link JibriRecorder} instance used to provide live streaming through
     * Jibri.
     */
    private JibriRecorder jibriRecorder;

    /**
     * The {@link JibriSipGateway} instance which provides video SIP gateway
     * services for this conference.
     */
    private JibriSipGateway jibriSipGateway;

    private ChatRoomRoleManager chatRoomRoleManager;

    /**
     * Indicates if this instance has been started (initialized).
     */
    private final AtomicBoolean started = new AtomicBoolean(false);

    /**
     * A timeout task which will terminate media session of the user who is
     * sitting alone in the room for too long.
     */
    private Future<?> singleParticipantTout;

    /**
     * A task to stop the conference if no participants or breakout rooms are present after a timeout.
     * It's triggered when the conference is first created, or when the last participant leaves with an indication
     * that it will join a breakout room.
     */
    private Future<?> conferenceStartTimeout;

    private final Object conferenceStartTimeoutLock = new Object();

    /**
     * Reconnect timer. Used to stop the conference if XMPP connection is not restored in a given time.
     */
    private Future<?> reconnectTimeout;

    /**
     * Whether participants being invited to the conference as a result of joining (as opposed to having already
     * joined) should be invited with the "start audio muted" option.
     */
    private boolean startAudioMuted = false;

    /**
     * Whether participants being invited to the conference as a result of joining (as opposed to having already
     * joined) should be invited with the "start video muted" option.
     */
    private boolean startVideoMuted = false;

    /**
     * The name of shared Etherpad document. Is advertised through MUC Presence
     * by Jicofo user.
     */
    private final String etherpadName;

    /**
     * Maintains all colibri sessions for this conference.
     */
    private ColibriSessionManager colibriSessionManager;

    /**
     * Listener for events from {@link #colibriSessionManager}.
     */
    private final ColibriSessionManagerListener colibriSessionManagerListener = new ColibriSessionManagerListener();

    /**
     * The conference properties that we advertise in presence in the XMPP MUC.
     */
    private final ConcurrentHashMap<String, String> conferenceProperties = new ConcurrentHashMap<>();

    /**
     * See {@link JitsiMeetConference#includeInStatistics()}
     */
    private final boolean includeInStatistics;

    private final BridgeSelectorEventHandler bridgeSelectorEventHandler = new BridgeSelectorEventHandler();

    @NotNull private final XmppServices xmppServices;
    @NotNull private final BridgeSelector bridgeSelector;
    @Nullable private final JibriDetector jibriDetector;
    @Nullable private final JibriDetector sipJibriDetector;
    @Nullable private final AuthenticationAuthority authenticationAuthority;
    @NotNull private final FocusManager focusManager;

    /**
     * Whether to enable transcription via a colibri export. Volatile because it is written from the room metadata
     * thread and read from the thread joining the room (see {@link #joinTheRoom()}), and vice versa for
     * {@link #meetingId}: each thread must see the other's write for one of them to initialize colibri.
     */
    private volatile boolean enableTranscription = false;

    /**
     * Whether the room has a voice agent still to be served (not failed/ended); like transcription, forces a bridge
     * for a lone human.
     */
    private volatile boolean hasAgents = false;

    /**
     * Stores the sources advertised by all participants in the conference, mapped by their JID.
     */
    private final ValidatingConferenceSourceMap conferenceSources = new ValidatingConferenceSourceMap(
            ConferenceConfig.config.getMaxSsrcsPerUser(),
            ConferenceConfig.config.getMaxSsrcGroupsPerUser(),
            ConferenceConfig.config.getValidateSourceNames()
    );

    /**
     * Manages live-translation synthetic sources and the translator connect, driven by the
     * {@code audioTranslationRequests} room metadata.
     */
    private final ConferenceTranslationManager translationManager;

    /**
     * Manages voice-agent synthetic endpoints and their connects, driven by the {@code agents} room metadata.
     */
    private final ConferenceAgentManager agentManager;

    /**
     * Whether the limit on the number of audio senders is currently hit.
     */
    private boolean audioLimitReached = false;

    /**
     * Whether the limit on the number of video senders is currently hit.
     */
    private boolean videoLimitReached = false;

    /**
     * Requested bridge version from a pin. null if not pinned.
     */
    private final String jvbVersion;

    /**
     * Whether broadcasting to visitors is currently enabled.
     * TODO: support changing it.
     */
    private final boolean visitorsBroadcastEnabled = VisitorsConfig.config.getAutoEnableBroadcast();

    @NotNull private final Instant createdInstant = Instant.now();

    /**
     * The unique meeting ID for this conference. We expect this to be set by the XMPP server in the MUC config form.
     * If for some reason it's not present, we'll generate a local UUID. The field is nullable, but always non-null
     * after the MUC has been joined. Volatile, see {@link #enableTranscription}.
     */
    @Nullable
    private volatile String meetingId;

    /** Presence extensions set from the outside which are to be added to the presence in each MUC. */
    private final Map<QName, ExtensionElement> presenceExtensions = new ConcurrentHashMap<>();

    /**
     * Creates new instance of {@link JitsiMeetConferenceImpl}.
     *
     * @param roomName name of MUC room that is hosting the conference.
     * @param listener the listener that will be notified about this instance events.
     * @param logLevel (optional) the logging level to be used by this instance. See {@link #logger} for more details.
     */
    public JitsiMeetConferenceImpl(
            @NotNull EntityBareJid roomName,
            ConferenceListener listener,
            @NotNull Map<String, String> properties,
            Level logLevel,
            String jvbVersion,
            boolean includeInStatistics,
            @NotNull XmppServices xmppServices,
            @NotNull BridgeSelector bridgeSelector,
            @Nullable JibriDetector jibriDetector,
            @Nullable JibriDetector sipJibriDetector,
            @Nullable AuthenticationAuthority authenticationAuthority,
            @NotNull FocusManager focusManager)
    {
        logger = new LoggerImpl(JitsiMeetConferenceImpl.class.getName(), logLevel);
        logger.addContext("room", roomName.toString());

        // The translation sources and the sources of the agents take their SSRCs from the same minter.
        SyntheticSsrcMinter syntheticSsrcMinter = new SyntheticSsrcMinter(conferenceSources);
        translationManager = new ConferenceTranslationManager(conferenceSources, syntheticSsrcMinter, logger);
        clientRequirementsHandler = new ClientRequirementsHandler(logger);
        agentManager = new ConferenceAgentManager(
                conferenceSources, syntheticSsrcMinter, roomName.toString(), logger, this::getVoiceAgentConsent);

        this.config = new JitsiMeetConfig(properties);

        this.roomName = roomName;
        this.listener = listener;
        this.etherpadName = createSharedDocumentName();
        this.includeInStatistics = includeInStatistics;

        this.xmppServices = xmppServices;
        this.bridgeSelector = bridgeSelector;
        this.jibriDetector = jibriDetector;
        this.sipJibriDetector = sipJibriDetector;
        this.authenticationAuthority = authenticationAuthority;
        this.focusManager = focusManager;
        this.jvbVersion = jvbVersion;

        scheduleConferenceStartTimeout();

        visitorCodecs = new PreferenceAggregator(
            logger,
            (codecs) -> {
                setConferenceProperty(
                    ConferenceProperties.KEY_VISITOR_CODECS,
                    String.join(",", codecs)
                );
                return null;
            });

        logger.info("Created new conference.");
    }

    @Override
    @Nullable
    public String getMeetingId()
    {
        return meetingId;
    }

    @Nullable
    @Override
    public EntityBareJid getMainRoomJid()
    {
        return mainRoomJid;
    }

    @Override
    public List<EntityBareJid> getVisitorRoomsJids()
    {
        return this.visitorChatRooms.values().stream().map(ChatRoom::getRoomJid)
            .collect(Collectors.toList());
    }

    /**
     * @return the colibri session manager, late init.
     */
    private ColibriSessionManager getColibriSessionManager()
    {
        if (colibriSessionManager == null)
        {
            // We initialize colibriSessionManager only after having joined the room, so meetingId must be set.
            String meetingId = Objects.requireNonNull(this.meetingId);
            colibriSessionManager = new ColibriV2SessionManager(
                    xmppServices.getServiceConnection().getXmppConnection(),
                    bridgeSelector,
                    getRoomName().toString(),
                    meetingId,
                    config.getRtcStatsEnabled(),
                    jvbVersion,
                    logger);
            colibriSessionManager.addListener(colibriSessionManagerListener);

            // Apply the transcription state (and text-translation languages) received before colibri existed.
            applyTranscriptionState(colibriSessionManager, meetingId);

            // Apply any live-translation requests received before colibri was initialized.
            translationManager.reapply(colibriSessionManager, meetingId);

            // Apply any voice-agent requests received before colibri was initialized.
            agentManager.reapply(colibriSessionManager, meetingId);
        }
        return colibriSessionManager;
    }

    /**
     * The voice-agent consent advertised in presence: endpoint id (the MUC nickname) to the ids of the agents the
     * member consented to share audio with. Members without consent are omitted.
     */
    @NotNull
    private Map<String, Set<String>> getVoiceAgentConsent()
    {
        ChatRoom chatRoom = this.chatRoom;
        if (chatRoom == null)
        {
            return Collections.emptyMap();
        }

        Map<String, Set<String>> consent = new HashMap<>();
        for (ChatRoomMember member : chatRoom.getMembers())
        {
            Set<String> agentIds = member.getVoiceAgentConsent();
            if (!agentIds.isEmpty())
            {
                consent.put(member.getName(), agentIds);
            }
        }
        return consent;
    }

    /**
     * Starts conference focus processing, bind listeners and so on...
     *
     * @throws Exception if error occurs during initialization. Instance is
     *         considered broken in that case. Its stop method will be called
     *         before throwing the exception to perform deinitialization where
     *         possible. {@link ConferenceListener}s will be notified that this
     *         conference has ended.
     */
    public void start()
        throws Exception
    {
        if (!started.compareAndSet(false, true))
        {
            return;
        }

        try
        {
            XmppProvider clientXmppProvider = getClientXmppProvider();

            bridgeSelector.addHandler(bridgeSelectorEventHandler);

            if (clientXmppProvider.getRegistered())
            {
                joinTheRoom();
            }

            if (jibriDetector != null)
            {
                jibriRecorder
                    = new JibriRecorder(
                            this,
                            jibriDetector,
                            logger);
            }

            if (sipJibriDetector != null)
            {
                jibriSipGateway
                    = new JibriSipGateway(
                            this,
                            sipJibriDetector,
                            logger);
            }
        }
        catch (Exception e)
        {
            try
            {
                stop();
            }
            catch (Exception x)
            {
                logger.warn("An exception was caught while invoking stop()", x);
            }

            throw e;
        }
    }

    /**
     * Stops the conference, disposes colibri channels and releases all
     * resources used by the focus.
     */
    public void stop()
    {
        if (!started.compareAndSet(true, false))
        {
            return;
        }

        visitorCount.stop();

        if (jibriSipGateway != null)
        {
            try
            {
                jibriSipGateway.shutdown();
            }
            catch (Exception e)
            {
                logger.error("jibriSipGateway.shutdown error", e);
            }
            jibriSipGateway = null;
        }

        if (jibriRecorder != null)
        {
            try
            {
                jibriRecorder.shutdown();
            }
            catch (Exception e)
            {
                logger.error("jibriRecorder.shutdown error", e);
            }
            jibriRecorder = null;
        }

        bridgeSelector.removeHandler(bridgeSelectorEventHandler);

        if (colibriSessionManager != null)
        {
            colibriSessionManager.removeListener(colibriSessionManagerListener);
        }

        // No agent allocation may create a session for the agent alone once the conference is over.
        agentManager.stop();
        try
        {
            expireBridgeSessions();
        }
        catch (Exception e)
        {
            logger.error("disposeConference error", e);
        }

        try
        {
            leaveTheRoom();
        }
        catch (Exception e)
        {
            logger.error("leaveTheRoom error", e);
        }

        logger.info("Stopped.");
        if (includeInStatistics())
        {
            ConferenceMetrics.conferenceSeconds.addAndGet(
                    Duration.between(createdInstant, Instant.now()).toMillis() / 1000.0);
        }
        if (listener != null)
        {
            listener.conferenceEnded(this);
        }
    }

    /**
     * Returns <tt>true</tt> if the conference has been successfully started.
     */
    @Override
    public boolean isStarted()
    {
        return started.get();
    }

    /**
     * Initialize {@link #meetingId}, given an optional value coming from the chat room configuration. If no valid
     * meeting ID is provided, a random UUID will be generated.
     * @param chatRoomMeetingId the meeting ID that was set in the chat room configuration.
     * @throws RuntimeException if the meeting ID is already in use by another conference.
     */
    private void setMeetingId(String chatRoomMeetingId)
    {
        if (meetingId != null)
        {
            logger.error("Meeting ID is already set: " + meetingId + ", will not replace.");
            return;
        }

        String meetingId;
        if (isBlank(chatRoomMeetingId))
        {
            meetingId = UUID.randomUUID().toString();
            if (includeInStatistics)
            {
                logger.warn("No meetingId set for the MUC. Generating one locally.");
            }
        }
        else
        {
            meetingId = chatRoomMeetingId;
        }

        if (!listener.meetingIdSet(this, meetingId))
        {
            logger.error("Failed to set a unique meeting ID.");
            throw new RuntimeException("Failed to set a unique meeting ID.");
        }

        this.meetingId = meetingId;
        logger.addContext("meeting_id", meetingId);
    }
    /**
     * Joins the conference room.
     *
     * @throws Exception if we have failed to join the room for any reason
     */
    private void joinTheRoom()
        throws Exception
    {
        logger.info("Joining " + roomName);

        ChatRoom chatRoom = getClientXmppProvider().createRoom(roomName, logger.getLevel());
        this.chatRoom = chatRoom;
        chatRoom.addListener(chatRoomListener);

        ChatRoomInfo chatRoomInfo = chatRoom.join();
        setMeetingId(chatRoomInfo.getMeetingId());
        // Transcription may have been enabled by the initial room metadata, before the meeting ID was known.
        maybeInitColibriForTranscription();

        mainRoomJid = chatRoomInfo.getMainRoomJid();

        if (authenticationAuthority != null)
        {
            chatRoomRoleManager = new AuthenticationRoleManager(chatRoom, authenticationAuthority);
            chatRoom.addListener(chatRoomRoleManager);
            chatRoomRoleManager.grantOwnership();
        }
        // We do not use auto-owner in breakout rooms.
        else if (ConferenceConfig.config.enableAutoOwner() && mainRoomJid == null)
        {
            chatRoomRoleManager = new AutoOwnerRoleManager(chatRoom);
            chatRoom.addListener(chatRoomRoleManager);
            chatRoomRoleManager.grantOwnership();
        }

        Collection<ExtensionElement> presenceExtensions = new ArrayList<>();

        // Advertise shared Etherpad document
        presenceExtensions.add(EtherpadPacketExt.forDocumentName(etherpadName));

        ComponentVersionsExtension versionsExtension = new ComponentVersionsExtension();
        versionsExtension.addComponentVersion(
                ComponentVersionsExtension.COMPONENT_FOCUS,
                CurrentVersionImpl.VERSION.toString());
        presenceExtensions.add(versionsExtension);

        setConferenceProperty(
            ConferenceProperties.KEY_SUPPORTS_SESSION_RESTART,
            Boolean.TRUE.toString(),
            false);

        if (VisitorsConfig.config.getEnabled())
        {
            setConferenceProperty(
                ConferenceProperties.KEY_VISITORS_ENABLED,
                Boolean.TRUE.toString(),
                false
            );
        }

        presenceExtensions.add(createConferenceProperties());
        this.presenceExtensions.forEach((qName, extension) -> presenceExtensions.add(extension));

        // updates presence with presenceExtensions and sends it
        chatRoom.addPresenceExtensions(presenceExtensions);
    }

    /**
     * Sets a conference property and sends an updated presence stanza in the
     * MUC.
     * @param key the key of the property.
     * @param value the value of the property.
     */
    private void setConferenceProperty(@NotNull String key, @NotNull String value)
    {
        setConferenceProperty(key, value, true);
    }

    /**
     * Sets a conference property and optionally (depending on
     * {@code updatePresence}) sends an updated presence stanza in the
     * MUC.
     * @param key the key of the property.
     * @param value the value of the property.
     * @param updatePresence {@code true} to send an updated presence stanza,
     * and {@code false} to only add the property locally. This is useful to
     * allow updating multiple properties but sending a single presence update.
     */
    private void setConferenceProperty(@NotNull String key, @NotNull String value, boolean updatePresence)
    {
        String oldValue = conferenceProperties.put(key, value);
        ChatRoom chatRoom = this.chatRoom;
        if (updatePresence && chatRoom != null && !value.equals(oldValue))
        {
            ConferenceProperties newProps = createConferenceProperties();
            chatRoom.setPresenceExtension(newProps);

            for (final ChatRoom visitorChatRoom: visitorChatRooms.values())
            {
                visitorChatRoom.setPresenceExtension(newProps);
            }
        }
    }

    @Override
    public void setPresenceExtension(@NotNull ExtensionElement extension)
    {
        presenceExtensions.put(extension.getQName(), extension);

        ChatRoom chatRoom = this.chatRoom;
        if (chatRoom != null)
        {
            chatRoom.setPresenceExtension(extension);
        }
        for (final ChatRoom visitorChatRoom: visitorChatRooms.values())
        {
            visitorChatRoom.setPresenceExtension(extension);
        }
    }

    private ConferenceProperties createConferenceProperties()
    {
        ConferenceProperties conferenceProperties = new ConferenceProperties();
        this.conferenceProperties.forEach(conferenceProperties::put);
        return conferenceProperties;
    }

    /**
     * Process the new number of audio senders reported by the chat room.
     */
    private void onNumAudioSendersChanged(int numAudioSenders)
    {
        boolean newValue = numAudioSenders >= ConferenceConfig.config.getMaxAudioSenders();
        if (audioLimitReached != newValue)
        {
            audioLimitReached = newValue;
            setConferenceProperty("audio-limit-reached", String.valueOf(audioLimitReached));
        }
    }

    /**
     * Process the new number of video senders reported by the chat room.
     */
    private void onNumVideoSendersChanged(int numVideoSenders)
    {
        boolean newValue = numVideoSenders >= ConferenceConfig.config.getMaxVideoSenders();
        if (videoLimitReached != newValue)
        {
            videoLimitReached = newValue;
            setConferenceProperty("video-limit-reached", String.valueOf(videoLimitReached));
        }
    }

    /**
     * Leaves the conference room.
     */
    private void leaveTheRoom()
    {
        if (chatRoom == null)
        {
            logger.error("Chat room already left!");
            return;
        }

        if (chatRoomRoleManager != null)
        {
            chatRoom.removeListener(chatRoomRoleManager);
            chatRoomRoleManager.stop();
        }

        // first disconnect vnodes before leaving
        final List<ExtensionElement> disconnectVnodeExtensions;
        final List<ChatRoom> visitorChatRoomsToLeave;
        synchronized (visitorChatRooms)
        {
            disconnectVnodeExtensions = visitorChatRooms.keySet().stream()
                    .map(DisconnectVnodePacketExtension::new).collect(Collectors.toList());
            visitorChatRoomsToLeave = new ArrayList<>(visitorChatRooms.values());
            visitorChatRooms.clear();
        }

        final ChatRoom chatRoomToLeave = chatRoom;
        chatRoom.removeListener(chatRoomListener);
        chatRoom = null;

        TaskPools.getIoPool().submit(() ->
        {
            try
            {
                if (!disconnectVnodeExtensions.isEmpty())
                {
                    xmppServices.getVisitorsManager()
                            .sendIqToComponentAndGetResponse(roomName, disconnectVnodeExtensions);
                }
            }
            catch (Exception e)
            {
                // Expected when the connection is down. The rooms below must still be left.
                logger.warn("Failed to disconnect the visitor nodes: " + e.getMessage());
            }
            finally
            {
                // Always leave the rooms. Otherwise they stay active and block a new conference for the same room.
                visitorChatRoomsToLeave.forEach(visitorChatRoom ->
                {
                    try
                    {
                        visitorChatRoom.removeAllListeners();
                        visitorChatRoom.leave();
                    }
                    catch (Exception e)
                    {
                        logger.error("Failed to leave visitor room", e);
                    }
                });
                chatRoomToLeave.leave();
            }
        });
    }

    /**
     * Handles a new {@link ChatRoomMember} joining the {@link ChatRoom}: invites it as a {@link Participant} to the
     * conference if there are enough members.
     */
    private void onMemberJoined(@NotNull ChatRoomMember chatRoomMember)
    {
        // Detect a race condition in which this thread runs before EntityCapsManager's async StanzaListener that
        // populates the JID to NodeVerHash cache. If that's the case calling getFeatures() would result in an
        // unnecessary disco#info request being sent. That's not an unrecoverable problem, but just yielding should
        // avoid sending disco#info in most cases.
        Presence presence = chatRoomMember.getPresence();
        CapsExtension caps = presence == null ? null : presence.getExtension(CapsExtension.class);
        if ((caps != null) && caps.getHash() != null
                && EntityCapsManager.getNodeVerHashByJid(chatRoomMember.getOccupantJid()) == null)
        {
            logger.info("Caps extension present, but JID does not exist in EntityCapsManager.");
            Thread.yield();
        }

        // Trigger feature discovery before we acquire the lock. The features will be saved in the ChatRoomMember
        // instance, and the call might block for a disco#info request.
        chatRoomMember.getFeatures();

        synchronized (participantLock)
        {
            cancelConferenceStartTimeout();
            // Make sure it's still a member of the room.
            if (chatRoomMember.getChatRoom().getChatMember(chatRoomMember.getOccupantJid()) != chatRoomMember)
            {
                logger.warn("ChatRoomMember is no longer a member of its room. Will not invite.");
                return;
            }

            if (chatRoomMember.getRole() == MemberRole.VISITOR && !VisitorsConfig.config.getEnabled())
            {
                logger.warn("Ignoring a visitor because visitors are not configured:" + chatRoomMember.getName());
                return;
            }

            String room = ", room=";
            if (chatRoomMember.getChatRoom() == chatRoom)
            {
                room += "main";
            }
            else
            {
                room += chatRoomMember.getChatRoom().getRoomJid();
            }
            logger.info(
                    "Member joined:" + chatRoomMember.getName()
                            + " stats-id=" + chatRoomMember.getStatsId()
                            + " region=" + chatRoomMember.getRegion()
                            + " audioMuted=" + chatRoomMember.isAudioMuted()
                            + " videoMuted=" + chatRoomMember.isVideoMuted()
                            + " role=" + chatRoomMember.getRole()
                            + " isJibri=" + chatRoomMember.isJibri()
                            + " isJigasi=" + chatRoomMember.isJigasi()
                            + " isTranscriber=" + chatRoomMember.isTranscriber()
                            + room);

            // Are we ready to start ?
            if (!checkMinParticipants())
            {
                return;
            }

            // Cancel single participant timeout when someone joins ?
            cancelSingleParticipantTimeout();

            if (participants.isEmpty())
            {
                inviteAllChatMembers();
            }
            // Only the one who has just joined
            else
            {
                inviteChatMember(chatRoomMember);
            }
        }
    }

    /**
     * Invites the members of the main room and the visitors whose features are already discovered.
     *
     * This is called with {@link #participantLock} held, so it must not wait for the feature discovery of a member.
     * A member whose feature discovery has not completed is skipped. It is invited from its own
     * {@link #onMemberJoined(ChatRoomMember)}, which runs on a separate thread and waits for the discovery before it
     * acquires the lock.
     */
    private void inviteAllChatMembers()
    {
        for (final ChatRoomMember member : chatRoom.getMembers())
        {
            inviteChatMemberIfReady(member);
        }
        for (final ChatRoom visitorChatRoom: visitorChatRooms.values())
        {
            for (final ChatRoomMember member : visitorChatRoom.getMembers())
            {
                if (member.getRole() == MemberRole.VISITOR)
                {
                    inviteChatMemberIfReady(member);
                }
            }
        }
    }

    private void inviteChatMemberIfReady(ChatRoomMember member)
    {
        if (member.getFeaturesReady())
        {
            inviteChatMember(member);
        }
        else
        {
            logger.info("Not inviting " + member.getName() + " yet, feature discovery has not completed.");
        }
    }

    /**
     * Adds a {@link ChatRoomMember} to the conference. Creates the
     * {@link Participant} instance corresponding to the {@link ChatRoomMember}.
     * established and videobridge channels being allocated.
     *
     * @param chatRoomMember the chat member to be invited into the conference. Its features must be discovered already
     * (see {@link ChatRoomMember#getFeaturesReady()}), because they are read with {@link #participantLock} held.
     */
    private void inviteChatMember(ChatRoomMember chatRoomMember)
    {
        synchronized (participantLock)
        {
            // Participant already connected ?
            if (participants.get(chatRoomMember.getOccupantJid()) != null)
            {
                return;
            }

            // This does not block, because the callers make sure that the features are discovered.
            Set<Features> features = chatRoomMember.getFeatures();

            // An endpoint which does not advertise the capabilities that the deployment requires is not invited. It
            // stays in the MUC, so it can still use the features which do not need a media session (e.g. chat).
            if (!clientRequirementsHandler.checkAndNotify(chatRoomMember))
            {
                return;
            }

            logger.info("Creating participant " + chatRoomMember.getName() + " with features=" + features);
            final Participant participant = new Participant(
                    chatRoomMember,
                    this,
                    xmppServices.getJingleHandler(),
                    logger,
                    features);

            ConferenceMetrics.participants.inc();
            if (!features.contains(Features.START_MUTED_RMD))
            {
                ConferenceMetrics.participantsNoStartMutedRmd.inc();
            }

            boolean added = (participants.put(chatRoomMember.getOccupantJid(), participant) == null);
            if (added)
            {
                if (participant.getChatMember().getRole() == MemberRole.VISITOR)
                {
                    visitorAdded(participant.getChatMember().getVideoCodecs());
                }
            }

            inviteParticipant(participant, false, true);
        }
    }

    /**
     * Invites a {@link Participant} to the conference. Selects the bridge to use and starts a new
     * {@link ParticipantInviteRunnable} to allocate COLIBRI channels and initiate
     * a Jingle session with the {@link Participant}.
     * @param participant the participant to invite.
     * @param reInvite whether the participant is to be re-invited or invited for the first time.
     */
    private void inviteParticipant(@NotNull Participant participant, boolean reInvite, boolean justJoined)
    {
        // Colibri channel allocation and jingle invitation take time, so schedule them on a separate thread.
        ParticipantInviteRunnable channelAllocator = new ParticipantInviteRunnable(
                this,
                getColibriSessionManager(),
                participant,
                hasToStartAudioMuted(justJoined),
                hasToStartVideoMuted(justJoined),
                reInvite,
                logger
        );

        participant.setInviteRunnable(channelAllocator);
        TaskPools.getIoPool().execute(Context.current().wrap(channelAllocator));
    }

    /**
     * Whether {@code participant} is still part of the conference and {@code jingleSession} is still its current
     * session, i.e. the participant has not left and has not been re-invited since. Call with participantLock held.
     */
    private boolean isSessionCurrent(@NotNull Participant participant, @NotNull JingleSession jingleSession)
    {
        return participants.get(participant.getMucJid()) == participant
                && participant.getJingleSession() == jingleSession;
    }

    @NotNull EndpointSourceSet getSourcesForParticipant(@NotNull Participant participant)
    {
        EndpointSourceSet s = conferenceSources.get(participant.getEndpointId());
        return s != null ? s : EndpointSourceSet.EMPTY;
    }

    /**
     * Returns true if a participant should be invited with the "start audio muted" option given that they just
     * joined or are being re-invited (depending on the value of {@code justJoined}.
     */
    private boolean hasToStartAudioMuted(boolean justJoined)
    {
        if (startAudioMuted && justJoined)
        {
            return true;
        }

        int limit = ConferenceConfig.config.getMaxAudioSenders();
        Integer startAudioMutedInt = config.getStartAudioMuted();
        if (startAudioMutedInt != null)
        {
            limit = Math.min(limit, startAudioMutedInt);
        }
        return getParticipantCount() > limit;
    }

    /**
     * Returns true if a participant should be invited with the "start video muted" option given that they just
     * joined or are being re-invited (depending on the value of {@code justJoined}.
     */
    private boolean hasToStartVideoMuted(boolean justJoined)
    {
        if (startVideoMuted && justJoined)
        {
            return true;
        }

        int limit = ConferenceConfig.config.getMaxVideoSenders();
        Integer startVideoMutedInt = config.getStartVideoMuted();
        if (startVideoMutedInt != null)
        {
            limit = Math.min(limit, startVideoMutedInt);
        }
        return getParticipantCount() > limit;
    }

    /**
     * Returns {@code true} if there are enough participants in the room to start a conference.
     */
    private boolean checkMinParticipants()
    {
        ChatRoom chatRoom = getChatRoom();
        if (chatRoom == null)
        {
            return false;
        }
        int minParticipants = ConferenceConfig.config.getMinParticipants();
        // When the conference exports media (e.g. to a transcriber), start sessions immediately without waiting for
        // min-participants: the exported media is consumed even if nobody else is in the conference. A requested
        // voice agent counts too: its connect can only exist once a session does.
        if (hasColibriConnects() || hasAgents)
        {
            minParticipants = 1;
        }
        // Members which were not invited because they miss a required capability do not count, because they can not
        // send or receive media.
        int memberCount = chatRoom.getMemberCount()
                + visitorChatRooms.values().stream().mapToInt(ChatRoom::getMemberCount).sum()
                - clientRequirementsHandler.getRejectedCount();
        return memberCount >= minParticipants;
    }

    /**
     * Expires all COLIBRI conferences.
     */
    private void expireBridgeSessions()
    {
        // If the conference is being disposed the timeout is not needed
        // anymore
        cancelSingleParticipantTimeout();

        if (colibriSessionManager != null)
        {
            colibriSessionManager.expire();
        }
    }

    private void onMemberKicked(ChatRoomMember chatRoomMember)
    {
        synchronized (participantLock)
        {
            logger.info("Member kicked: " + chatRoomMember.getName());

            onMemberLeft(chatRoomMember);
        }
    }

    private void onMemberLeft(ChatRoomMember chatRoomMember)
    {
        synchronized (participantLock)
        {
            logger.info("Member left:" + chatRoomMember.getName());
            boolean wasRejected = clientRequirementsHandler.memberLeft(chatRoomMember);
            Participant leftParticipant = participants.get(chatRoomMember.getOccupantJid());
            if (leftParticipant != null)
            {
                // We don't send source-remove, because the participant leaving the MUC will notify other participants
                // that the sources need to be removed (and we want to minimize signaling in large conferences).
                terminateParticipant(
                        leftParticipant,
                        Reason.GONE,
                        null,
                        /* no need to send session-terminate - gone */ false,
                        /* no need to send source-remove */ false,
                        /* not reinviting */ false);
            }
            else if (!wasRejected)
            {
                logger.warn("Participant not found for " + chatRoomMember.getName()
                        + ". Terminated already or never started?");
            }

            if (participants.size() == 1)
            {
                rescheduleSingleParticipantTimeout();
            }
            else if (participants.isEmpty())
            {
                expireBridgeSessions();
            }
        }

        // The member's consent left with it.
        agentManager.reapply(colibriSessionManager, meetingId);

        maybeStop(chatRoomMember);
    }

    /**
     * Stop the conference if there are no members and there are no associated breakout room.
     * @param chatRoomMember The participant leaving if any.
     */
    private void maybeStop(ChatRoomMember chatRoomMember)
    {
        ChatRoom chatRoom = this.chatRoom;
        if (chatRoom == null || chatRoom.getMemberCount() == 0)
        {
            if (focusManager.hasBreakoutRooms(roomName))
            {
                logger.info("Breakout rooms still present, will not stop.");
            }
            else if (chatRoomMember != null
                    && chatRoomMember.getPresence() != null
                    && BREAKOUT_SWITCHING_STATUS.equals(chatRoomMember.getPresence().getStatus()))
            {
                logger.info("Member moving to breakout room, will not stop.");
                scheduleConferenceStartTimeout();
            }
            else
            {
                logger.info("Last member left, stopping.");
                stop();
            }
        }
    }

    /**
     * Signal to this conference that one of its associated breakout conferences ended.
     */
    public void breakoutConferenceEnded()
    {
        maybeStop(null);
    }

    private void terminateParticipant(
            Participant participant,
            @NotNull Reason reason,
            String message,
            boolean sendSessionTerminate,
            boolean sendSourceRemove,
            boolean willReinvite)
    {
        logger.info(String.format(
                "Terminating %s, reason: %s, send session-terminate: %s",
                participant.getChatMember().getName(),
                reason,
                sendSessionTerminate));

        synchronized (participantLock)
        {
            participant.terminateJingleSession(reason, message, sendSessionTerminate);

            // We can use updateParticipant=false here, because we'll call removeParticipant below.
            removeParticipantSources(participant, sendSourceRemove, false);

            Participant removed = participants.remove(participant.getChatMember().getOccupantJid());
            logger.info(
                    "Removed participant " + participant.getChatMember().getName() + " removed=" + (removed != null));
            if (!willReinvite && removed != null)
            {
                if (includeInStatistics())
                {
                    ConferenceMetrics.endpointSeconds.addAndGet(participant.durationSeconds());
                }
                if (removed.getChatMember().getRole() == MemberRole.VISITOR)
                {
                    visitorRemoved(removed.getChatMember().getVideoCodecs());
                }
            }
        }

        getColibriSessionManager().removeParticipant(participant.getEndpointId());
    }

    @Override
    public void componentsChanged(@NotNull Set<XmppProvider.Component> components)
    {
    }

    @Override
    public void registrationChanged(boolean registered)
    {
        if (registered)
        {
            logger.info("XMPP reconnected");

            if (this.reconnectTimeout != null)
            {
                this.reconnectTimeout.cancel(true);
                this.reconnectTimeout = null;
            }
            else
            {
                logger.error("Reconnected but not supposed to be here:" + roomName);
            }

            XMPPConnection connection = chatRoom.getXmppProvider().getXmppConnection();
            if (connection instanceof XMPPTCPConnection && !((XMPPTCPConnection) connection).streamWasResumed())
            {
                logger.error("Reconnected without resuming, give up and stop.");

                // This is a connect without resumption, so make sure we fix the state, by stopping
                // all clients will reload the state will be fine when they invite us again.
                stop();
            }
        }
        else
        {
            logger.info("XMPP disconnected.");
            XMPPConnection connection = chatRoom.getXmppProvider().getXmppConnection();

            if (connection instanceof XMPPTCPConnection
                && ((XMPPTCPConnection) connection).isSmEnabled())
            {
                logger.info("XMPP will wait for a reconnect.");
                reconnectTimeout = TaskPools.getScheduledPool().schedule(
                        this::stop,
                        XmppConfig.client.getReplyTimeout().toMillis(),
                        TimeUnit.MILLISECONDS);
            }
            else
            {
                stop();
            }
        }
    }

    @Nullable
    public Participant getParticipant(@NotNull Jid occupantJid)
    {
        return participants.get(occupantJid);
    }

    @Override
    public MemberRole getRoleForMucJid(Jid mucJid)
    {
        if (chatRoom == null)
        {
            return null;
        }

        for (ChatRoomMember member : chatRoom.getMembers())
        {
            if (member.getOccupantJid().equals(mucJid))
            {
                return member.getRole();
            }
        }
        return null;
    }

    /**
     * Handles a notification that a participant's ICE session failed.
     *
     * @param participant the participant whose ICE session failed.
     * @param bridgeSessionId the ID of the bridge session that failed.
     */
    public void iceFailed(@NotNull Participant participant, String bridgeSessionId)
    {
        Pair<Bridge, String> existingBridgeSession
                = getColibriSessionManager().getBridgeSessionId(participant.getEndpointId());
        if (Objects.equals(bridgeSessionId, existingBridgeSession.getSecond()))
        {
            logger.info(String.format(
                    "Received ICE failed notification from %s, bridge-session ID: %s",
                    participant.getEndpointId(),
                    bridgeSessionId));
            if (existingBridgeSession.getFirst() != null)
            {
                existingBridgeSession.getFirst().endpointRequestedRestart();
            }
            // Remove the endpoint first, otherwise the new allocation fails because the participant already exists.
            getColibriSessionManager().removeParticipant(participant.getEndpointId());
            reInviteParticipant(participant);
        }
        else
        {
            logger.info(String.format(
                    "Ignored ICE failed notification for invalid session, participant: %s, bridge session ID: %s",
                    participant.getEndpointId(),
                    bridgeSessionId));
        }
    }

    /**
     * Handles a request from a {@link Participant} for an in-place ICE restart. The bridge is asked to create a new
     * ICE agent with fresh credentials while the existing one keeps carrying media; its response is handled
     * asynchronously and relayed back to the participant via
     * {@link ColibriSessionManager.Listener#endpointIceRestarted}.
     *
     * @param bridgeSessionId the ID of the bridge session the participant wants restarted.
     *
     * @throws InvalidBridgeSessionIdException if bridgeSessionId doesn't match the ID of the (colibri) session that
     * the participant currently has.
     */
    void iceRestart(@NotNull Participant participant, String bridgeSessionId)
    throws InvalidBridgeSessionIdException
    {
        Pair<Bridge, String> existingBridgeSession
                = getColibriSessionManager().getBridgeSessionId(participant.getEndpointId());
        if (!Objects.equals(bridgeSessionId, existingBridgeSession.getSecond()))
        {
            throw new InvalidBridgeSessionIdException(bridgeSessionId + " is not a currently active session");
        }

        // Note that unlike a full restart request we intentionally do not call Bridge.endpointRequestedRestart(): an
        // in-place ICE restart is normally triggered by the client's network changing and is not a signal that the
        // bridge is failing ICE.
        logger.info("ICE restart: requesting one from the bridge for " + participant.getEndpointId()
                + ", bridge-session ID: " + bridgeSessionId);
        getColibriSessionManager().restartIce(participant.getEndpointId());
    }

    /**
     * Handles a request from a {@link Participant} to terminate its session and optionally start it again.
     *
     * @param bridgeSessionId the ID of the bridge session that the participant requested to be terminated.
     * @param reinvite whether to start a new session after the current one is terminated.
     *
     * @throws InvalidBridgeSessionIdException if bridgeSessionId doesn't match the ID of the (colibri) session that
     * the participant currently has.
     */
    void terminateSession(
            @NotNull Participant participant,
            String bridgeSessionId,
            boolean reinvite)
    throws InvalidBridgeSessionIdException
    {
        // TODO: maybe move the bridgeSessionId logic to Participant
        Pair<Bridge, String> existingBridgeSession
                = getColibriSessionManager().getBridgeSessionId(participant.getEndpointId());
        if (!Objects.equals(bridgeSessionId, existingBridgeSession.getSecond()))
        {
            throw new InvalidBridgeSessionIdException(bridgeSessionId + " is not a currently active session");
        }

        if (reinvite && existingBridgeSession.getFirst() != null)
        {
            existingBridgeSession.getFirst().endpointRequestedRestart();
        }

        synchronized (participantLock)
        {
            terminateParticipant(
                    participant,
                    Reason.SUCCESS,
                    (reinvite) ? "reinvite requested" : null,
                    /* do not send session-terminate */ false,
                    /* do send source-remove */ true,
                    reinvite);

            if (reinvite)
            {
                participants.put(participant.getChatMember().getOccupantJid(), participant);
                inviteParticipant(participant, false, false);
            }
        }
    }

    /**
     * Advertises new sources across all conference participants by using
     * 'source-add' Jingle notification.
     *
     * @param sourceOwner the <tt>Participant</tt> who owns the sources.
     * @param sources the sources to propagate.
     */
    private void propagateNewSources(Participant sourceOwner, EndpointSourceSet sources)
    {
        if (sources.isEmpty())
        {
            logger.debug("No new sources to propagate.");
            return;
        }

        final ConferenceSourceMap conferenceSourceMap = new ConferenceSourceMap(sourceOwner.getEndpointId(), sources);

        participants.values().stream()
            .filter(otherParticipant -> otherParticipant != sourceOwner)
            .forEach(participant -> participant.addRemoteSources(conferenceSourceMap));
    }


    /**
     * Update the transport information for a participant. Callback called when we receive a 'transport-info', the info
     * is forwarded to the videobridge.
     *
     * @param jingleSession the Jingle session on which the participant signaled the transport.
     * @return {@code false} if the request was ignored, because the participant left or {@code jingleSession} is no
     * longer its session. {@code true} otherwise.
     */
    public boolean updateTransport(
            @NotNull Participant participant,
            @NotNull JingleSession jingleSession,
            @NotNull IceUdpTransportPacketExtension transport)
    {
        // Check and update the bridge under participantLock, which is also held when the session is terminated, so
        // that the transport of an old session is not sent to the endpoint of a new session after a re-invite. Unlike
        // addSource, the bridge update is inside the lock, because a re-check after the update can not undo it. This is
        // safe: the colibri request is sent asynchronously, and reInviteParticipants and terminateParticipant already
        // update the bridge with participantLock held.
        synchronized (participantLock)
        {
            if (!isSessionCurrent(participant, jingleSession))
            {
                return false;
            }
            getColibriSessionManager().updateParticipant(
                    participant.getEndpointId(),
                    transport,
                    null /* no change in sources, just transport */,
                    null,
                    false);
        }
        return true;
    }

    /**
     * Attempts to add sources from {@code participant} to the conference.
     *
     * @param participant the participant that is adding the sources.
     * @param jingleSession the Jingle session on which the participant signaled the sources.
     * @param sourcesAdvertised the sources that the participant is adding
     * @return {@code false} if the request was ignored, because the participant left or {@code jingleSession} is no
     * longer its session. {@code true} otherwise.
     *
     * @throws SenderCountExceededException if the sender limits in the conference have been exceeded
     * @throws ValidationFailedException if the addition of the sources would result in an invalid state of the
     * conference sources (e.g. if there is a conflict with another participant, or the resulting source set for the
     * participant is invalid).
     */
    public boolean addSource(
            @NotNull Participant participant,
            @NotNull JingleSession jingleSession,
            @NotNull EndpointSourceSet sourcesAdvertised)
    throws SenderCountExceededException, ValidationFailedException
    {
        boolean rejectedAudioSource = sourcesAdvertised.getHasAudio() &&
                chatRoom.getAudioSendersCount() >= ConferenceConfig.config.getMaxAudioSenders();
        boolean rejectedVideoSource = sourcesAdvertised.getHasVideo() &&
                chatRoom.getVideoSendersCount() >= ConferenceConfig.config.getMaxVideoSenders();

        if (rejectedAudioSource || rejectedVideoSource)
        {
            throw new SenderCountExceededException(
                    "Sender count exceeded for: " + (rejectedAudioSource ? "audio " : "")
                            + (rejectedVideoSource ? "video" : ""));
        }

        // Hold participantLock from the check until the sources are propagated. See acceptSession.
        synchronized (participantLock)
        {
            if (!isSessionCurrent(participant, jingleSession))
            {
                return false;
            }
            EndpointSourceSet sourcesAccepted
                    = conferenceSources.tryToAdd(participant.getEndpointId(), sourcesAdvertised);
            logger.debug(() -> "Accepted sources from " + participant.getEndpointId() + ": " + sourcesAccepted);

            if (sourcesAccepted.isEmpty())
            {
                // This shouldn't happen as the sources were non-empty, but none were accepted (there should have been
                // an exception above)
                logger.warn("Stop processing source-add, no new sources added: " + participant.getEndpointId());
                return true;
            }

            // Updates source groups on the bridge
            // We may miss the notification, but the state will be synced up after conference has been relocated to
            // the new bridge
            getColibriSessionManager().updateParticipant(
                    participant.getEndpointId(),
                    null,
                    participant.getSources(),
                    null,
                    false);
            propagateNewSources(participant, sourcesAccepted);
        }

        // A newly-added audio source may be the base source for a pending translation request.
        translationManager.reapply(colibriSessionManager, meetingId);
        // Agent exports name the consenting members' audio sources.
        agentManager.reapply(colibriSessionManager, meetingId);
        return true;
    }

    /**
     * Handles a request from a participant to remove sources.
     *
     * @param jingleSession the Jingle session on which the participant signaled the source removal.
     * @return {@code false} if the request was ignored, because the participant left or {@code jingleSession} is no
     * longer its session. {@code true} otherwise.
     * @throws ValidationFailedException if the request failed because the resulting source set for the participant
     * is invalid, or the participant was not allowed to remove some of the sources.
     */
    public boolean removeSources(
            @NotNull Participant participant,
            @NotNull JingleSession jingleSession,
            @NotNull EndpointSourceSet sourcesRequestedToBeRemoved)
        throws ValidationFailedException
    {
        String participantId = participant.getEndpointId();
        logger.debug(
                () -> "Received source removal request from " + participantId + ": " + sourcesRequestedToBeRemoved);

        // Check and remove under participantLock, which is also held when the session is terminated, so that a
        // request from an old session does not remove the sources that the participant signaled on a new session.
        // The bridge update and the source-remove to the other participants are inside the lock too, so that they
        // can not interleave with a re-invite (see updateTransport for why this is safe).
        synchronized (participantLock)
        {
            if (!isSessionCurrent(participant, jingleSession))
            {
                return false;
            }

            EndpointSourceSet sourcesAcceptedToBeRemoved
                    = conferenceSources.tryToRemove(participantId, sourcesRequestedToBeRemoved);
            logger.debug(
                    () -> "Accepted sources to remove from " + participantId + ": " + sourcesAcceptedToBeRemoved);

            if (sourcesAcceptedToBeRemoved.isEmpty())
            {
                logger.warn(
                        "No sources or groups to be removed from " + participantId
                                + ". The requested sources to remove: " + sourcesRequestedToBeRemoved);
                return true;
            }

            getColibriSessionManager().updateParticipant(
                    participant.getEndpointId(),
                    null,
                    participant.getSources(),
                    null,
                    false);

            sendSourceRemove(new ConferenceSourceMap(participantId, sourcesAcceptedToBeRemoved), participant);
        }

        // A sender may have removed the audio source being translated; re-evaluate synthetic translation sources.
        translationManager.reapply(colibriSessionManager, meetingId);
        agentManager.reapply(colibriSessionManager, meetingId);
        return true;
    }

    /**
     * Handles a "session-accept" or "transport-accept" request from a participant.
     * @param jingleSession the Jingle session on which the request was received.
     * @return {@code false} if the request was ignored, because the participant left or {@code jingleSession} is no
     * longer its session. {@code true} otherwise.
     */
    boolean acceptSession(
            @NotNull Participant participant,
            @NotNull JingleSession jingleSession,
            @NotNull EndpointSourceSet sourcesAdvertised,
            IceUdpTransportPacketExtension transport,
            @Nullable InitialLastN initialLastN)
    throws ValidationFailedException
    {
        String participantId = participant.getEndpointId();

        // The request is processed on the Jingle IQ queue, so the participant may have left or been re-invited (and
        // had its sources removed) in the meantime. Check under participantLock, which is also held when the session
        // is terminated, so that the old sources are not added back to the conference. Keep holding it until the
        // bridge is updated and the sources are propagated. Otherwise a re-invite can complete in between, and the
        // old transport and sources go to the new endpoint on the bridge. The colibri update does not wait for the
        // bridge, and reInviteParticipants already calls it with participantLock held.
        synchronized (participantLock)
        {
            if (!isSessionCurrent(participant, jingleSession))
            {
                return false;
            }
            EndpointSourceSet sourcesAccepted = EndpointSourceSet.EMPTY;
            if (!sourcesAdvertised.isEmpty())
            {
                sourcesAccepted = conferenceSources.tryToAdd(participantId, sourcesAdvertised);
            }

            getColibriSessionManager().updateParticipant(
                    participantId,
                    transport,
                    getSourcesForParticipant(participant),
                    initialLastN,
                    false);

            if (!sourcesAccepted.isEmpty())
            {
                logger.info("Accepted initial sources from " + participantId + ": " + sourcesAccepted);
                // Propagate [participant]'s sources to the other participants.
                propagateNewSources(participant, sourcesAccepted);
            }
            else
            {
                logger.debug("Session accepted with no sources.");
            }
        }

        // The initial sources may include the base audio source for a pending translation request.
        translationManager.reapply(colibriSessionManager, meetingId);
        agentManager.reapply(colibriSessionManager, meetingId);

        // Now that the Jingle session is ready, signal any sources from other participants to [participant].
        participant.sendQueuedRemoteSources();
        return true;
    }

    /**
     * Removes a participant's sources from the conference.
     *
     * @param participant the participant whose sources are to be removed.
     * @param sendSourceRemove Whether to send source-remove IQs to the remaining participants.
     */
    private void removeParticipantSources(
            @NotNull Participant participant,
            boolean sendSourceRemove,
            boolean updateParticipant)
    {
        String participantId = participant.getEndpointId();
        EndpointSourceSet sourcesRemoved = conferenceSources.remove(participantId);

        if (sourcesRemoved != null && !sourcesRemoved.isEmpty())
        {
            if (updateParticipant)
            {
                getColibriSessionManager().updateParticipant(
                        participant.getEndpointId(),
                        null,
                        participant.getSources(),
                        null,
                        true);
            }

            if (sendSourceRemove)
            {
                sendSourceRemove(new ConferenceSourceMap(participantId, sourcesRemoved), participant);
            }
        }

        // The participant (a potential translation sender) is gone; drop any synthetic translation sources for it.
        translationManager.reapply(colibriSessionManager, meetingId);
        agentManager.reapply(colibriSessionManager, meetingId);
    }

    /**
     * Send a source-remove message to all participant except for {@code except}.
     * @param sources the sources to be contained in the source-remove message.
     * @param except a participant to not send a source-remove to.
     */
    private void sendSourceRemove(ConferenceSourceMap sources, Participant except)
    {
        if (sources.isEmpty())
        {
            logger.debug("No sources to remove.");
            return;
        }

        participants.values().stream()
                .filter(participant -> participant != except)
                .forEach(participant -> participant.removeRemoteSources(sources));
    }

    /**
     * @return all sources in the conference.
     */
    @NotNull
    public ConferenceSourceMap getSources()
    {
        return conferenceSources.unmodifiable();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NotNull
    public EntityBareJid getRoomName()
    {
        return roomName;
    }

    @NotNull
    public XmppProvider getClientXmppProvider()
    {
        return xmppServices.getClientConnection();
    }

    /**
     * Checks if this conference has a member with a specific occupant JID. Note that we check for the existence of a
     * member in the chat room instead of a {@link Participant} (it's not clear whether the distinction is important).
     * @param jid the occupant JID of the member.
     * @return true if the conference has a member with occupant JID {@code jid}.
     */
    public boolean hasMember(Jid jid)
    {
        ChatRoom chatRoom = this.chatRoom;
        return hasMember(jid, chatRoom) || visitorChatRooms.values().stream().anyMatch(c -> hasMember(jid, c));
    }

    private boolean hasMember(Jid jid, ChatRoom chatRoom)
    {
        return chatRoom != null
                && (jid instanceof EntityFullJid)
                && chatRoom.getChatMember((EntityFullJid) jid) != null;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NotNull
    public MuteResult handleMuteRequest(
            @NotNull Jid muterJid,
            @NotNull Jid toBeMutedJid,
            boolean doMute,
            @NotNull MediaType mediaType)
    {
        Participant muter = getParticipant(muterJid);
        if (muter == null)
        {
            logger.warn("Muter participant not found, jid=" + muterJid);
            return MuteResult.ERROR;
        }
        // Only moderators can mute others
        if (!muterJid.equals(toBeMutedJid) && !MemberRoleKt.hasModeratorRights(muter.getChatMember().getRole()))
        {
            logger.warn("Mute not allowed for non-moderator " + muterJid);
            return MuteResult.NOT_ALLOWED;
        }

        Participant participant = getParticipant(toBeMutedJid);
        if (participant == null)
        {
            logger.warn("Participant to be muted not found, jid=" + toBeMutedJid);
            return MuteResult.ERROR;
        }

        // process unmuting
        if (!doMute)
        {
            // do not allow unmuting other participants even for the moderator
            if (!muterJid.equals(toBeMutedJid))
            {
                logger.warn("Unmute not allowed, muterJid=" + muterJid + ", toBeMutedJid=" + toBeMutedJid);
                return MuteResult.NOT_ALLOWED;
            }
            // Moderators are allowed to unmute without being in the whitelist
            else if (!participant.hasModeratorRights()
                && !this.chatRoom.isMemberAllowedToUnmute(toBeMutedJid, mediaType))
            {
                logger.warn("Unmute not allowed due to av moderation for jid=" + toBeMutedJid);
                return MuteResult.NOT_ALLOWED;
            }
        }

        if (participant.shouldSuppressForceMute())
        {
            logger.warn("Force mute suppressed, returning NOT_ALLOWED:" + participant);
            return MuteResult.NOT_ALLOWED;
        }

        logger.info("Will " + (doMute ? "mute" : "unmute") + " " + toBeMutedJid + " on behalf of " + muterJid
            + " for " + mediaType);

        boolean colibriMuteState;
        MediaType colibriMediaType;
        if (mediaType == MediaType.AUDIO)
        {
            colibriMuteState = !chatRoom.isMemberAllowedToUnmute(toBeMutedJid, MediaType.AUDIO);
            colibriMediaType = MediaType.AUDIO;
        }
        else
        {
            colibriMuteState = !chatRoom.isMemberAllowedToUnmute(toBeMutedJid, MediaType.VIDEO) &&
                !chatRoom.isMemberAllowedToUnmute(toBeMutedJid, MediaType.DESKTOP);
            colibriMediaType = MediaType.VIDEO;
        }
        getColibriSessionManager().mute(participant.getEndpointId(), colibriMuteState, colibriMediaType);

        return MuteResult.SUCCESS;
    }

    @Override
    @NotNull
    public JsonNode getRtcstatsState()
    {
        return getDebugState(false);
    }

    @Override
    @NotNull
    public JsonNode getDebugState()
    {
        return getDebugState(true);
    }

    /**
     * @param full when false some high volume fields that aren't needed for rtcstats are suppressed.
     */
    private ObjectNode getDebugState(boolean full)
    {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("name", roomName.toString());
        String meetingId = this.meetingId;
        if (meetingId != null)
        {
            o.put("meeting_id", meetingId);
        }
        o.set("config", config.getDebugState());
        ChatRoom chatRoom = this.chatRoom;
        if (chatRoom == null)
        {
            o.putNull("chat_room");
        }
        else
        {
            o.set("chat_room", chatRoom.getDebugState());
        }
        ObjectNode participantsJson = JsonNodeFactory.instance.objectNode();
        for (Participant participant : participants.values())
        {
            participantsJson.set(participant.getEndpointId(), participant.getDebugState(full));
        }
        o.set("participants", participantsJson);
        o.set("client_requirements", clientRequirementsHandler.getDebugState());
        //o.set("jibri_recorder", jibriRecorder.getDebugState());
        //o.set("jibri_sip_gateway", jibriSipGateway.getDebugState());
        ChatRoomRoleManager chatRoomRoleManager = this.chatRoomRoleManager;
        if (chatRoomRoleManager == null)
        {
            o.putNull("chat_room_role_manager");
        }
        else
        {
            o.set("chat_room_role_manager", chatRoomRoleManager.getDebugState());
        }
        o.put("started", started.get());
        o.put("start_audio_muted", startAudioMuted);
        o.put("start_video_muted", startVideoMuted);
        if (colibriSessionManager != null)
        {
            o.set("colibri_session_manager", colibriSessionManager.getDebugState());
        }
        o.set("conference_properties", MAPPER.valueToTree(conferenceProperties));
        o.put("include_in_statistics", includeInStatistics);
        o.set("conference_sources", conferenceSources.toJson());
        o.set("reserved_sources", conferenceSources.reservedToJson());
        o.put("audio_limit_reached", audioLimitReached);
        o.put("video_limit_reached", videoLimitReached);

        int visitorCount = 0;
        int participantCount = 0;
        int jibriCount = 0;
        int jigasiCount = 0;
        int transcriberCount = 0;
        synchronized (participantLock)
        {
            for (Participant p : participants.values())
            {
                participantCount++;
                ChatRoomMember member = p.getChatMember();
                if (member.getRole() == MemberRole.VISITOR)
                {
                    visitorCount++;
                }
                if (member.isJibri())
                {
                    jibriCount++;
                }
                if (member.isTranscriber())
                {
                    transcriberCount++;
                }
                // Only count non-transcribing jigasis
                else if (member.isJigasi())
                {
                    jigasiCount++;
                }
            }
        }
        o.put("visitor_count", visitorCount);
        o.set("visitor_codecs", visitorCodecs.debugState());
        o.put("participant_count", participantCount);
        o.put("jibri_count", jibriCount);
        o.put("jigasi_count", jigasiCount);
        o.put("transcriber_count", transcriberCount);

        return o;
    }

    /**
     * Mutes all participants (except jibri or jigasi without "audioMute" support). Will block for colibri responses.
     */
    @Override
    public void muteAllParticipants(@NotNull MediaType mediaType, EntityFullJid actor)
    {
        Set<Participant> participantsToMute = new HashSet<>();
        synchronized (participantLock)
        {
            for (Participant participant : participants.values())
            {
                if (participant.shouldSuppressForceMute())
                {
                    logger.info("Will not mute a trusted participant without unmute support (jibri, jigasi): "
                            + participant);
                    continue;
                }

                // we skip the participant that enabled the av moderation
                if (participant.getMucJid().equals(actor))
                {
                    continue;
                }

                participantsToMute.add(participant);
            }
        }

        // Sync the colibri force mute state with the AV moderation state.
        // We assume this is successful. If for some reason it wasn't the colibri layer should handle it (e.g. remove a
        // broken bridge).
        MediaType colibriMediaType = mediaType == MediaType.AUDIO ? MediaType.AUDIO : MediaType.VIDEO;
        Set<MediaType> mediaTypes = mediaType == MediaType.AUDIO
            ? Collections.singleton(MediaType.AUDIO)
            : EnumSet.of(MediaType.VIDEO, MediaType.DESKTOP);
        Set<String> participantIdsToMute = new HashSet<>();
        Set<String> participantIdsToUnmute = new HashSet<>();
        for (Participant p : participantsToMute)
        {
            if (ChatRoomKt.isMemberAllowedToUnmute(chatRoom, p.getMucJid(), mediaTypes))
            {
                participantIdsToUnmute.add(p.getEndpointId());
            }
            else
            {
                participantIdsToMute.add(p.getEndpointId());
            }
        }

        if (!participantIdsToMute.isEmpty())
        {
            getColibriSessionManager().mute(
                    participantIdsToMute,
                    true,
                    colibriMediaType);
        }
        if (!participantIdsToUnmute.isEmpty())
        {
            getColibriSessionManager().mute(
                    participantIdsToUnmute,
                    false,
                    colibriMediaType);
        }

        // Signal to the participants that they are being muted.
        for (Participant participant : participantsToMute)
        {
            AbstractMuteIq muteIq = createMuteIq(mediaType);
            muteIq.setType(IQ.Type.set);
            muteIq.setTo(participant.getMucJid());
            muteIq.setMute(true);
            UtilKt.tryToSendStanza(getClientXmppProvider().getXmppConnection(), muteIq);
        }
    }

    /**
     * Returns current participants count. A participant is chat member who has
     * some videobridge and media state assigned(not just raw chat room member).
     * For example chat member which belongs to the focus never becomes
     * a participant.
     */
    @Override
    public int getParticipantCount()
    {
        return participants.size();
    }

    /**
     * This is read for every conference when the metrics are updated, so it does not acquire {@link #participantLock}:
     * a single busy conference must not delay the metrics and stats of the whole instance. The {@link #participants}
     * map is concurrent, so the result is at worst slightly out of date.
     */
    @Override
    public long getVisitorCount()
    {
        return participants.values().stream()
                .filter(p -> p.getChatMember().getRole() == MemberRole.VISITOR)
                .count();
    }

    public Map<Bridge, ConferenceBridgeProperties> getBridges()
    {
        ColibriSessionManager colibriSessionManager = this.colibriSessionManager;
        if (colibriSessionManager == null)
        {
            return Collections.emptyMap();
        }
        return colibriSessionManager.getBridges();
    }

    @Override
    public boolean moveEndpoint(@NotNull String endpointId, Bridge bridge)
    {
        if (bridge != null)
        {
            List<String> bridgeParticipants = colibriSessionManager.getParticipants(bridge);
            if (!bridgeParticipants.contains(endpointId))
            {
                logger.warn("Endpoint " + endpointId + " is not connected to bridge " + bridge.getJid());
                return false;
            }
        }
        ColibriSessionManager colibriSessionManager = this.colibriSessionManager;
        if (colibriSessionManager == null)
        {
            return false;
        }

        colibriSessionManager.removeParticipant(endpointId);
        return reInviteParticipantsById(Collections.singletonList(endpointId)) == 1;
    }

    @Override
    public int moveEndpoints(@NotNull Bridge bridge, int numEps)
    {
        logger.info("Moving " + numEps + " endpoints from " + bridge.getJid());
        ColibriSessionManager colibriSessionManager = this.colibriSessionManager;
        if (colibriSessionManager == null)
        {
            return 0;
        }
        List<String> participantIds
                = colibriSessionManager.getParticipants(bridge).stream().limit(numEps).collect(Collectors.toList());
        for (String participantId : participantIds)
        {
            colibriSessionManager.removeParticipant(participantId);
        }
        return reInviteParticipantsById(participantIds);
    }

    /**
     * Checks whether a request for a new endpoint to join this conference should be redirected to a visitor node.
     * @return the name of the visitor node if it should be redirected, and null otherwise.
     */
    @Override
    @Nullable
    public String redirectVisitor(boolean visitorRequested, @Nullable String userId, @Nullable String groupId)
        throws Exception
    {
        logger.debug("redirectVisitor visitorRequested=" + visitorRequested + ", userId=" + userId
            + ", groupId=" + groupId);
        if (!VisitorsConfig.config.getEnabled())
        {
            return null;
        }

        // We don't support both visitors and a lobby. Once a lobby is enabled we don't use visitors anymore.
        ChatRoom chatRoom = this.chatRoom;
        if (chatRoom != null)
        {
            if (chatRoom.getLobbyEnabled())
            {
                logger.debug("Lobby enabled, not redirecting.");
                return null;
            }
            if (Boolean.FALSE.equals(chatRoom.getVisitorsEnabled()))
            {
                logger.warn("Visitors are disabled, not redirecting.");
                return null;
            }
        }
        if (VisitorsConfig.config.getRequireMucConfigFlag())
        {
            if (chatRoom == null || !Boolean.TRUE.equals(chatRoom.getVisitorsEnabled()))
            {
                logger.debug("RequireMucConfigFlag is set, and the room does not have the flag, not redirecting.");
                return null;
            }
        }
        // We don't support visitors in breakout rooms.
        if (mainRoomJid != null)
        {
            logger.debug("This is a breakout room, not redirecting.");
            return null;
        }

        // Only the endpoints that ask to join as visitors go to a visitor node. The others join the main room, also
        // when the soft limit is reached or the conference already uses visitor nodes.
        if (chatRoom != null && chatRoom.getVisitorsByTokenOnly())
        {
            logger.debug("Visitors by token only, visitorRequested=" + visitorRequested);
            return visitorRequested ? selectVisitorNode() : null;
        }

        long participantCount = getUserParticipantCount();
        boolean visitorsAlreadyUsed;
        synchronized (visitorChatRooms)
        {
            visitorsAlreadyUsed = !visitorChatRooms.isEmpty();
        }

        int participantsSoftLimit = VisitorsConfig.config.getMaxParticipants();
        if (chatRoom != null && chatRoom.getParticipantsSoftLimit() != null && chatRoom.getParticipantsSoftLimit() > 0)
        {
            participantsSoftLimit = chatRoom.getParticipantsSoftLimit();
        }

        logger.debug("redirectVisitor: participantsSoftLimit=" + participantsSoftLimit
            + ", visitorsAlreadyUsed=" + visitorsAlreadyUsed
            + ", visitorRequested=" + visitorRequested
            + ", participantCount=" + participantCount
            + ", participantsSoftLimit=" + participantsSoftLimit);
        if (visitorsAlreadyUsed || visitorRequested || participantCount >= participantsSoftLimit)
        {
            return selectVisitorNode();
        }

        return null;
    }

    /**
     * Get the number of participants in the main room for the purpose of visitor node selection. Exclude participants
     * for jibri and transcribers, because they shouldn't count towards the max participant limit.
     */
    private long getUserParticipantCount()
    {
        ChatRoom chatRoom = this.chatRoom;
        if (chatRoom == null)
        {
            return 0;
        }

        return chatRoom.getMembers()
                .stream()
                .filter(m -> !m.isJibri() && !m.isTranscriber())
                .count();
    }

    /**
     * Selects a visitor node for a new participant, and joins the associated chat room if not already joined
     * @return the ID of the selected node, or null if the endpoint is to be sent to the main room.
     * @throws Exception if joining the chat room failed.
     */
    @Nullable
    private String selectVisitorNode()
            throws Exception
    {
        ChatRoom chatRoomToJoin;
        String node;

        synchronized (visitorChatRooms)
        {
            node = ConferenceUtilKt.selectVisitorNode(
                    visitorChatRooms,
                    xmppServices.getVisitorConnections());
            if (node == null)
            {
                logger.warn("Visitor node required, but none available.");
                return null;
            }
            if (visitorChatRooms.containsKey(node))
            {
                visitorChatRooms.get(node).visitorInvited();
                // Already joined.
                return node;
            }

            // Join a new visitor chat room on the selected [node].
            XmppProvider xmppProvider = xmppServices.getXmppVisitorConnectionByName(node);
            if (xmppProvider == null)
            {
                logger.error("No XMPP provider for node " + node);
                return null;
            }

            XmppVisitorConnectionConfig config = XmppConfig.getVisitors().get(node);
            if (config == null)
            {
                logger.error("No XMPP config for node " + node);
                return null;
            }

            EntityBareJid visitorMucJid = getVisitorMucJid(
                    roomName,
                    xmppServices.getClientConnection(),
                    xmppProvider);

            // Will call join after releasing the lock
            try
            {
                chatRoomToJoin = xmppProvider.createRoom(visitorMucJid, logger.getLevel());
            }
            catch (XmppProvider.RoomExistsException e)
            {
                // Most likely a conference for the same room just ended and has not left its visitor room yet.
                logger.warn(
                        "The visitor room on node " + node + " is still in use, not redirecting: " + e.getMessage());
                return null;
            }

            chatRoomToJoin.addListener(new VisitorChatRoomListenerImpl(chatRoomToJoin));

            visitorChatRooms.put(node, chatRoomToJoin);
            chatRoomToJoin.visitorInvited();
        }

        try
        {
            chatRoomToJoin.join();
        }
        catch (Exception e)
        {
            // Do not keep a room that we failed to join. We would never join it, and we would keep sending visitors
            // to it because of the check above.
            logger.error("Failed to join the visitor room on node " + node, e);
            synchronized (visitorChatRooms)
            {
                visitorChatRooms.remove(node, chatRoomToJoin);
            }
            chatRoomToJoin.removeAllListeners();
            chatRoomToJoin.leave();
            throw e;
        }

        // The room may have been discarded while we were joining it, for example because the node was restarted.
        // Leave it, otherwise we stay in a MUC that we do not track anymore.
        synchronized (visitorChatRooms)
        {
            if (visitorChatRooms.get(node) != chatRoomToJoin)
            {
                logger.warn("The visitor room on node " + node + " was discarded while we were joining it.");
                chatRoomToJoin.removeAllListeners();
                chatRoomToJoin.leave();
                return null;
            }
        }

        Collection<ExtensionElement> presenceExtensions = new ArrayList<>();

        ComponentVersionsExtension versionsExtension = new ComponentVersionsExtension();
        versionsExtension.addComponentVersion(
                ComponentVersionsExtension.COMPONENT_FOCUS,
                CurrentVersionImpl.VERSION.toString());
        presenceExtensions.add(versionsExtension);

        // TODO: what do we want to include in presence in visitor MUCs? Do we need to keep their conference
        // properties up to date?
        presenceExtensions.add(createConferenceProperties());

        this.presenceExtensions.forEach((qName, extension) -> presenceExtensions.add(extension));
        // updates presence with presenceExtensions and sends it
        chatRoomToJoin.addPresenceExtensions(presenceExtensions);

        if (this.visitorsBroadcastEnabled)
        {
            VisitorsManager visitorsManager = xmppServices.getVisitorsManager();
            visitorsManager.sendIqToComponent(
                    roomName,
                    Collections.singletonList(new ConnectVnodePacketExtension(node)));
        }
        else
        {
            logger.info("Redirected visitor, broadcast not enabled yet.");
        }
        return node;
    }

    @Override
    public void visitorConnectionReset(@NotNull String node)
    {
        final ChatRoom staleChatRoom;
        synchronized (visitorChatRooms)
        {
            staleChatRoom = visitorChatRooms.remove(node);
        }

        if (staleChatRoom == null)
        {
            // This conference does not use the node.
            return;
        }

        logger.info("The connection to visitor node " + node + " was reset, discarding the visitor room.");
        discardVisitorChatRoom(node, staleChatRoom);
    }

    /**
     * Clean up after a visitor {@link ChatRoom} that we are not joined in anymore. Terminate the visitors that were
     * in the room, leave the room, and tell the visitors component to stop sending visitors to the node.
     *
     * The caller must remove the room from {@link #visitorChatRooms} first.
     *
     * @param node the ID of the visitor node that the room is on.
     * @param staleChatRoom the room to discard.
     */
    private void discardVisitorChatRoom(@NotNull String node, @NotNull ChatRoom staleChatRoom)
    {
        TaskPools.getIoPool().submit(() ->
        {
            try
            {
                // We are not in the room anymore, so we do not receive presence for the visitors leaving it. Without
                // this they leak, because each one keeps a Participant and an endpoint on a bridge.
                for (ChatRoomMember member : staleChatRoom.getMembers())
                {
                    if (member.getRole() == MemberRole.VISITOR)
                    {
                        onMemberLeft(member);
                    }
                }
            }
            catch (Exception e)
            {
                logger.error("Failed to terminate the visitors of the stale room on node " + node, e);
            }
            finally
            {
                // Always leave the room. Otherwise it stays active and blocks a new room on this node.
                try
                {
                    staleChatRoom.removeAllListeners();
                    staleChatRoom.leave();
                }
                catch (Exception e)
                {
                    logger.error("Failed to leave the stale visitor room on node " + node, e);
                }
            }
        });

        xmppServices.getVisitorsManager().sendIqToComponent(
                roomName, Collections.singletonList(new DisconnectVnodePacketExtension(node)));
    }

    private void onBridgeUp(Jid bridgeJid)
    {
        // Check if we're not shutting down
        if (!started.get())
        {
            return;
        }

        //TODO: if one of our bridges failed, we should have invited its
        // participants to another one. Here we should re-invite everyone if
        // the conference is not running (e.g. there was a single bridge and
        // it failed, then in was brought up).
        if (chatRoom != null && checkMinParticipants() && getColibriSessionManager().getBridgeCount() == 0)
        {
            logger.info("New bridge available, will try to restart: " + bridgeJid);

            synchronized (participantLock)
            {
                reInviteParticipants(participants.values());
            }
        }
    }

    private int reInviteParticipantsById(@NotNull List<String> participantIdsToReinvite)
    {
        return reInviteParticipantsById(participantIdsToReinvite, true);
    }

    private int reInviteParticipantsById(@NotNull List<String> participantIdsToReinvite, boolean updateParticipant)
    {
        // A voice agent's synthetic endpoint has no Participant: the agent manager re-allocates it instead.
        List<String> agentIds = new ArrayList<>();
        for (String id : participantIdsToReinvite)
        {
            if (agentManager.manages(id))
            {
                agentIds.add(id);
            }
        }
        if (!agentIds.isEmpty())
        {
            agentManager.endpointsRemoved(agentIds, colibriSessionManager, meetingId);
            participantIdsToReinvite = new ArrayList<>(participantIdsToReinvite);
            participantIdsToReinvite.removeAll(agentIds);
        }

        int n = participantIdsToReinvite.size();
        if (n == 0)
        {
            return agentIds.size();
        }

        List<Participant> participantsToReinvite = new ArrayList<>();
        synchronized (participantLock)
        {
            for (Participant participant : participants.values())
            {
                if (participantsToReinvite.size() == n)
                {
                    break;
                }
                if (participantIdsToReinvite.contains(participant.getEndpointId()))
                {
                    participantsToReinvite.add(participant);
                }
            }
            if (participantsToReinvite.size() != participantIdsToReinvite.size())
            {
                logger.error("Can not re-invite all participants, no Participant object for some of them.");
            }
            reInviteParticipants(participantsToReinvite, updateParticipant);
        }
        ConferenceMetrics.participantsMoved.addAndGet(participantsToReinvite.size());
        // Re-allocated agents count as moved too (the move-endpoint API reports this number).
        return participantsToReinvite.size() + agentIds.size();
    }

    /**
     * A callback called by {@link ParticipantInviteRunnable} when
     * establishing the Jingle session with its participant fails.
     * @param channelAllocator the channel allocator which failed.
     */
    public void onInviteFailed(ParticipantInviteRunnable channelAllocator)
    {
        terminateParticipant(
                channelAllocator.getParticipant(),
                Reason.GENERAL_ERROR,
                "jingle session failed",
                /* send session-terminate */ true,
                /* send source-remove */ true,
                /* not reinviting */ false);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Nullable
    public ChatRoom getChatRoom()
    {
        return chatRoom;
    }

    /**
     * Creates the shared document name by either using the conference room name
     * or a random string, depending on configuration.
     *
     * @return the shared document name.
     */
    private String createSharedDocumentName()
    {
        if (ConferenceConfig.config.useRandomSharedDocumentName())
        {
            return UUID.randomUUID().toString().replaceAll("-", "");
        }
        else
        {
            return roomName.getLocalpart().toString();
        }
    }

    /**
     * An adapter for {@link #reInviteParticipants(Collection)}.
     *
     * @param participant the {@link Participant} to be re invited into the
     * conference.
     */
    private void reInviteParticipant(Participant participant)
    {
        ArrayList<Participant> l = new ArrayList<>(1);

        l.add(participant);

        reInviteParticipants(l);
    }

    /**
     * Re-invites {@link Participant}s into the conference.
     *
     * @param participants the list of {@link Participant}s to be re-invited.
     */
    private void reInviteParticipants(Collection<Participant> participants)
    {
        reInviteParticipants(participants, true);
    }

    /**
     * Re-invites {@link Participant}s into the conference.
     *
     * @param participants the list of {@link Participant}s to be re-invited.
     * @param updateParticipant flag to check if update participant call should be called.
     */
    private void reInviteParticipants(Collection<Participant> participants, boolean updateParticipant)
    {
        synchronized (participantLock)
        {
            for (Participant participant : participants)
            {
                participant.setInviteRunnable(null);
                boolean restartJingle = ConferenceConfig.config.getReinviteMethod() == ReinviteMethod.RestartJingle;

                if (restartJingle)
                {
                    removeParticipantSources(participant, true, updateParticipant);
                    participant.terminateJingleSession(Reason.SUCCESS, "moving", true);
                }
                else
                {
                    // The participant keeps its sources. In the per-source mode another bridge may inject its
                    // synthetic translation sources from now on, so these need new SSRCs.
                    // This has to run before inviteParticipant: the new allocation takes the sources of the
                    // participant from conferenceSources. The session manager has no endpoint for the participant at
                    // this point (every path to here removed it), so the manager signals nothing to a bridge.
                    translationManager.senderReinvited(participant.getEndpointId(), colibriSessionManager, meetingId);
                }

                // If were restarting the jingle session it's a fresh invite (reInvite = false), otherwise it's a
                // transport-replace (reInvite = true)
                inviteParticipant(participant, !restartJingle, false);
            }
        }
    }

    /**
     * (Re)schedules {@link SinglePersonTimeout}.
     */
    private void rescheduleSingleParticipantTimeout()
    {
        cancelSingleParticipantTimeout();

        if (hasColibriConnects())
        {
            // The bridge is exporting the participant's media (to a transcriber, translator, ...), so the session is
            // not idle. The timeout is re-armed if the connects go away (see ColibriSessionManagerListener).
            logger.info("Not scheduling single person timeout, the conference has active connects.");
            return;
        }

        long timeout = ConferenceConfig.config.getSingleParticipantTimeout().toMillis();

        singleParticipantTout = TaskPools.getScheduledPool().schedule(
                new SinglePersonTimeout(), timeout, TimeUnit.MILLISECONDS);

        logger.info("Scheduled single person timeout.");
    }

    private void cancelConferenceStartTimeout()
    {
        synchronized (conferenceStartTimeoutLock)
        {
            if (conferenceStartTimeout != null)
            {
                conferenceStartTimeout.cancel(true);
                conferenceStartTimeout = null;
            }
        }
    }

    /**
     * If there is a scheduled "conference start" timeout, cancel it and re-schedule with the configured delay. If
     * there isn't one scheduled, doesn't do anything.
     */
    public void rescheduleConferenceStartTimeout()
    {
        synchronized (conferenceStartTimeoutLock)
        {
            if (conferenceStartTimeout != null)
            {
                cancelConferenceStartTimeout();
                scheduleConferenceStartTimeout();
            }
        }
    }

    /**
     * Schedules conference start timeout.
     */
    private void scheduleConferenceStartTimeout()
    {
        synchronized (conferenceStartTimeoutLock)
        {
            cancelConferenceStartTimeout();
            conferenceStartTimeout = TaskPools.getScheduledPool().schedule(
                    () ->
                    {
                        if (includeInStatistics)
                        {
                            logger.info("Expiring due to initial timeout.");
                        }

                        // in case of last participant leaving to join a breakout room, we want to skip destroy
                        if (focusManager.hasBreakoutRooms(roomName))
                        {
                            logger.info("Breakout rooms present, will not stop.");
                            return;
                        }

                        stop();
                    },
                    ConferenceConfig.config.getConferenceStartTimeout().toMillis(),
                    TimeUnit.MILLISECONDS);
        }
    }

    /** Called when a new visitor has been added to the conference. */
    private void visitorAdded(List<String> codecs)
    {
        visitorCount.adjustValue(+1);
        if (codecs != null)
        {
            visitorCodecs.addPreference(codecs);
        }
    }

    /** Called when a new visitor has been added to the conference. */
    private void visitorRemoved(List<String> codecs)
    {
        visitorCount.adjustValue(-1);
        if (codecs != null)
        {
            visitorCodecs.removePreference(codecs);
        }
    }

    /**
     * Whether any colibri2 connects (transcriber, translator, ...) are desired for the conference, i.e. whether the
     * bridge is exporting media to an external consumer.
     */
    private boolean hasColibriConnects()
    {
        ColibriSessionManager colibriSessionManager = this.colibriSessionManager;
        return colibriSessionManager != null && colibriSessionManager.hasConnects();
    }

    /**
     * Cancels {@link SinglePersonTimeout}.
     */
    private void cancelSingleParticipantTimeout()
    {
        if (singleParticipantTout != null)
        {
            // This log is printed also when it's executed by the timeout thread itself
            logger.debug("Cancelling single person timeout.");

            singleParticipantTout.cancel(false);
            singleParticipantTout = null;
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NotNull
    public Set<String> getBridgeRegions()
    {
        return colibriSessionManager != null ? colibriSessionManager.getBridgeRegions() : Collections.emptySet();
    }

    @Override
    public boolean includeInStatistics()
    {
        return includeInStatistics;
    }

    @Override
    @NotNull
    public IqProcessingResult handleJibriRequest(@NotNull IqRequest<JibriIq> request)
    {
        IqProcessingResult result = new NotProcessed();
        if (started.get())
        {
            if (jibriRecorder != null)
            {
                result = jibriRecorder.handleJibriRequest(request);
            }
            if (result instanceof NotProcessed && jibriSipGateway != null)
            {
                result = jibriSipGateway.handleJibriRequest(request);
            }
        }
        return result;
    }

    @Override
    public boolean acceptJigasiRequest(@NotNull Jid from)
    {
        if (ConferenceConfig.config.getEnableModeratorChecks())
        {
            return MemberRoleKt.hasModeratorRights(getRoleForMucJid(from));
        }

        return true;
    }

    @Override
    public JibriRecorder getJibriRecorder()
    {
        return jibriRecorder;
    }

    @Override
    public JibriSipGateway getJibriSipGateway()
    {
        return jibriSipGateway;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String toString()
    {
        return String.format("JitsiMeetConferenceImpl[name=%s]", getRoomName());
    }

    @Override
    public boolean isRtcStatsEnabled()
    {
        return config.getRtcStatsEnabled();
    }

    private void setEnableTranscribing(boolean enable)
    {
        if (enableTranscription == enable)
        {
            return;
        }

        logger.info("Setting enableTranscribing=" + enable);
        enableTranscription = enable;
        setConferenceProperty(ConferenceProperties.KEY_AUDIO_RECORDING_ENABLED, enable ? "true" : "false");

        String meetingId = JitsiMeetConferenceImpl.this.meetingId;
        if (meetingId == null || !started.get())
        {
            // The new value will take effect when the room is joined and the meeting ID is set (see joinTheRoom()),
            // or when colibriSessionManager is initialized.
            return;
        }

        // The session manager is lazily initialized under participantLock (from the invite path); take the same lock
        // so that we do not race it.
        synchronized (participantLock)
        {
            if (colibriSessionManager == null)
            {
                maybeInitColibriForTranscription();
            }
            else
            {
                applyTranscriptionState(colibriSessionManager, meetingId);
            }

            // The transcriber connect lowers min-participants to 1 (see checkMinParticipants()). If we have members
            // but no invited participants yet (because we were waiting for min-participants), start the sessions now.
            if (enable && participants.isEmpty() && checkMinParticipants())
            {
                logger.info("Transcribing enabled with existing members, starting sessions.");
                inviteAllChatMembers();
            }
        }
    }

    /**
     * If transcription is enabled with a configured transcriber URL and the colibri session manager does not exist
     * yet (nobody has been allocated, e.g. because we are waiting for min-participants), initialize it now. The
     * initialization applies the transcription state, so that the transcriber connect is desired, and lowers
     * min-participants, before any participant is allocated. Does nothing before the meeting ID is set.
     */
    private void maybeInitColibriForTranscription()
    {
        String meetingId = this.meetingId;
        if (meetingId == null || !started.get())
        {
            return;
        }
        synchronized (participantLock)
        {
            if (colibriSessionManager == null && getTranscriberUrl(meetingId) != null)
            {
                getColibriSessionManager();
            }
        }
    }

    /**
     * @return the transcriber URL for this conference if transcription is enabled and a URL is configured, and
     * {@code null} otherwise.
     */
    private TemplatedUrl getTranscriberUrl(@NotNull String meetingId)
    {
        return enableTranscription ? TranscriptionConfig.config.getUrl(meetingId) : null;
    }

    /**
     * Apply the current transcription state ({@link #enableTranscription} and the room's transcription metadata) to
     * {@code colibriSessionManager}: create or remove the transcriber connect, and (re)apply the text-translation
     * languages to it.
     */
    private void applyTranscriptionState(
            @NotNull ColibriSessionManager colibriSessionManager,
            @NotNull String meetingId)
    {
        TemplatedUrl uri = getTranscriberUrl(meetingId);
        if (enableTranscription && uri == null)
        {
            logger.info("Transcription enabled, but no URL is configured.");
            return;
        }

        Pair<Map<String, String>, Map<String, String>> transcriptionParams = enableTranscription && chatRoom != null
            ? TranscriptionConfig.processTranscriptionMetadata(
                chatRoom.getTranscription(),
                TranscriptionConfig.config.getHttpHeaders())
            : new Pair<>(null, null);

        colibriSessionManager.setTranscriberUrl(
            uri,
            transcriptionParams.getFirst(),
            transcriptionParams.getSecond());

        // The transcriber connect was just created or removed; (re)apply the requested languages to it.
        updateTextTranslationLanguages();
    }

    /**
     * Signal the set of languages the transcriber should translate its transcripts into: the languages the members
     * request in their presence, together with the visitors' (which reach us through the room metadata).
     *
     * This is text translation. It is unrelated to the speech-to-speech translation that
     * {@link ConferenceTranslationManager} drives.
     *
     * Signaling an empty set stops translation, so this is also the path that releases languages when the last
     * member that wanted them leaves, or when transcription is turned off.
     */
    private void updateTextTranslationLanguages()
    {
        ColibriSessionManager colibriSessionManager = this.colibriSessionManager;
        if (colibriSessionManager == null)
        {
            // The languages are read from the room when the session manager is initialized.
            return;
        }

        ChatRoom chatRoom = this.chatRoom;
        Set<String> languages = enableTranscription && chatRoom != null
            ? chatRoom.getTranslationLanguages()
            : Collections.emptySet();

        colibriSessionManager.setTextTranslationLanguages(languages);
    }

    /**
     * The interface used to listen for conference events.
     */
    public interface ConferenceListener
    {
        /**
         * Event fired when conference has ended.
         * @param conference the conference instance that has ended.
         */
        void conferenceEnded(@NotNull JitsiMeetConferenceImpl conference);

        /**
         * Fire an event attempting to set the meeting ID for the conference. The implementation should return `false`
         * in case another meeting with the same ID already exists, which will result in an exception.
         * @param conference the conference.
         * @param meetingId the meetingId to attempt.
         * @return true if the given meetingId was free and was associated with the conference, false otherwise.
         */
        boolean meetingIdSet(@NotNull JitsiMeetConferenceImpl conference, @NotNull String meetingId);
    }

    /**
     * The task is scheduled with some delay when we end up with single
     * <tt>Participant</tt> in the room to terminate its media session. There
     * is no point in streaming media to the videobridge and using
     * the bandwidth when nobody is receiving it.
     */
    private class SinglePersonTimeout
            implements Runnable
    {
        @Override
        public void run()
        {
            synchronized (participantLock)
            {
                if (participants.size() == 1)
                {
                    if (hasColibriConnects())
                    {
                        // Connects were added after the timeout was scheduled.
                        logger.info("Not timing out single participant, the conference has active connects.");
                    }
                    else
                    {
                        Participant p = participants.values().stream().findFirst().orElse(null);
                        logger.info("Timing out single participant: " + p.getChatMember().getName());

                        terminateParticipant(
                                p,
                                Reason.EXPIRED,
                                "Idle session timeout",
                                /* send session-terminate */ true,
                                /* send source-remove */ false,
                                /* not reinviting */ false);

                        expireBridgeSessions();
                    }
                }
                else
                {
                    logger.error("Should never execute if more than 1 participant?");
                }
                singleParticipantTout = null;
            }
        }
    }

    private class BridgeSelectorEventHandler implements BridgeSelector.EventHandler
    {
        @Override
        public void bridgeIsShuttingDown(@NotNull Bridge bridge)
        {
            List<String> participantIdsToReinvite
                    = colibriSessionManager != null
                        ? colibriSessionManager.removeBridge(bridge) : Collections.emptyList();
            if (!participantIdsToReinvite.isEmpty())
            {
                logger.info("Bridge " + bridge.getJid() + " is shutting down, re-inviting " + participantIdsToReinvite);
                reInviteParticipantsById(participantIdsToReinvite);
            }
        }

        @Override
        public void bridgeFailedHealthCheck(@NotNull Bridge bridge)
        {
            removeBridge(bridge, "failed health check");
        }

        @Override
        public void bridgeRemoved(@NotNull Bridge bridge)
        {
            removeBridge(bridge, "was removed");
        }

        @Override
        public void bridgeAdded(Bridge bridge)
        {
            onBridgeUp(bridge.getJid());
        }

        private void removeBridge(@NotNull Bridge bridge, @NotNull String reason)
        {
            List<String> participantIdsToReinvite
                    = colibriSessionManager != null
                    ? colibriSessionManager.removeBridge(bridge) : Collections.emptyList();
            if (!participantIdsToReinvite.isEmpty())
            {
                logger.info("Re-inviting " + participantIdsToReinvite + " because " + bridge.getJid() + " " + reason);
                reInviteParticipantsById(participantIdsToReinvite);
            }
        }

    }

    /**
     * Handle events from members in one of the visitor MUCs.
     */
    private class VisitorChatRoomListenerImpl extends DefaultChatRoomListener
    {
        private final Logger logger = JitsiMeetConferenceImpl.this.logger.createChildLogger(
                VisitorChatRoomListenerImpl.class.getSimpleName());
        private final ChatRoom chatRoom;

        private VisitorChatRoomListenerImpl(ChatRoom chatRoom)
        {
            this.chatRoom = chatRoom;
            logger.addContext("visitor_muc", chatRoom.getRoomJid().toString());
        }

        @Override
        public void roomDestroyed(String reason)
        {
            logger.info("Visitor room destroyed with reason=" + reason);
            String vnode = null;
            synchronized (visitorChatRooms)
            {
                Map.Entry<String, ChatRoom> entry
                        = visitorChatRooms.entrySet().stream()
                            .filter(e -> e.getValue() == chatRoom).findFirst().orElse(null);
                if (entry != null)
                {
                    vnode = entry.getKey();
                    visitorChatRooms.remove(vnode);
                }
            }

            if (vnode != null)
            {
                discardVisitorChatRoom(vnode, chatRoom);
            }
        }

        @Override
        public void memberJoined(@NotNull ChatRoomMember member)
        {
            if (member.getRole() != MemberRole.VISITOR)
            {
                logger.debug("Ignoring non-visitor member of visitor room: " + member);
                return;
            }
            // Run in the IO pool because feature discovery may send disco#info and block for a response, and shouldn't
            // run in Smack's thread.
            TaskPools.getIoPool().submit(() -> onMemberJoined(member));
        }

        @Override
        public void memberKicked(@NotNull ChatRoomMember member)
        {
            if (member.getRole() != MemberRole.VISITOR)
            {
                logger.debug("Member kicked for non-visitor member of visitor room: " + member);
                return;
            }
            onMemberKicked(member);
        }

        @Override
        public void memberLeft(@NotNull ChatRoomMember member)
        {
            if (member.getRole() != MemberRole.VISITOR)
            {
                logger.debug("Member left for non-visitor member of visitor room: " + member);
                return;
            }
            onMemberLeft(member);
        }
    }

    private class ChatRoomListenerImpl implements ChatRoomListener
    {
        @Override
        public void roomDestroyed(String reason)
        {
            logger.info("Room destroyed with reason=" + reason);
            Span span = tracer.spanBuilder("conference.room-destroyed")
                    .setAllAttributes(TracingUtil.roomAttributes(chatRoom))
                    .setAttribute("conference.id", Objects.toString(meetingId))
                    .setAttribute("reason", Objects.toString(reason))
                    .startSpan();
            try (Scope s = span.makeCurrent())
            {
                stop();
            }
            catch (Throwable e)
            {
                span.setStatus(StatusCode.ERROR, Objects.toString(e.getMessage(), ""));
                throw e;
            }
            finally
            {
                span.end();
            }
        }

        @Override
        public void startMutedChanged(boolean startAudioMuted, boolean startVideoMuted)
        {
            JitsiMeetConferenceImpl.this.startAudioMuted = startAudioMuted;
            JitsiMeetConferenceImpl.this.startVideoMuted = startVideoMuted;
        }

        @Override
        public void memberJoined(@NotNull ChatRoomMember member)
        {
            // Run in the IO pool because feature discovery may send disco#info and block for a response, and shouldn't
            // run in Smack's thread.
            TaskPools.getIoPool().submit(() -> {
                Span span = tracer.spanBuilder("conference.member-joined")
                        .setAllAttributes(TracingUtil.memberAttributes(member))
                        .setAllAttributes(TracingUtil.roomAttributes(chatRoom))
                        .setAttribute("conference.id", Objects.toString(meetingId))
                        .startSpan();
                try (Scope s = span.makeCurrent())
                {
                    onMemberJoined(member);
                }
                catch (Throwable e)
                {
                    span.setStatus(StatusCode.ERROR, Objects.toString(e.getMessage(), ""));
                    throw e;
                }
                finally
                {
                    span.end();
                }
            });
        }

        @Override
        public void memberKicked(@NotNull ChatRoomMember member)
        {
            onMemberKicked(member);
        }

        @Override
        public void memberLeft(@NotNull ChatRoomMember member)
        {
            Span span = tracer.spanBuilder("conference.member-left")
                    .setAllAttributes(TracingUtil.memberAttributes(member))
                    .setAllAttributes(TracingUtil.roomAttributes(chatRoom))
                    .setAttribute("conference.id", Objects.toString(meetingId))
                    .startSpan();
            try (Scope s = span.makeCurrent())
            {
                onMemberLeft(member);
            }
            catch (Throwable e)
            {
                span.setStatus(StatusCode.ERROR, Objects.toString(e.getMessage(), ""));
                throw e;
            }
            finally
            {
                span.end();
            }
        }

        @Override
        public void localRoleChanged(@NotNull MemberRole newRole)
        {
            if (newRole != MemberRole.OWNER)
            {
                logger.warn(
                    "Stopping, because the local role changed to " + newRole + " (owner privileges are required).");
                stop();
            }
        }

        @Override
        public void memberPresenceChanged(@NotNull ChatRoomMember member)
        {
            // Voice-agent consent is carried in presence.
            agentManager.reapply(colibriSessionManager, meetingId);
        }

        @Override
        public void numAudioSendersChanged(int numAudioSenders)
        {
            onNumAudioSendersChanged(numAudioSenders);
        }

        @Override
        public void numVideoSendersChanged(int numVideoSenders)
        {
            onNumVideoSendersChanged(numVideoSenders);
        }

        @Override
        public void transcribingEnabledChanged(boolean enabled)
        {
            setEnableTranscribing(enabled);
        }

        @Override
        public void translationLanguagesChanged()
        {
            updateTextTranslationLanguages();
        }

        @Override
        public void audioTranslationRequestsChanged(@NotNull Map<String, ? extends List<String>> requests)
        {
            // Merge any per-room translator headers (e.g. a per-customer usage token delivered on the
            // admin-only metadata path) over the static config headers; null falls back to config headers.
            Map<String, String> translationHeaders = TranslationConfig.processTranslationMetadata(
                    chatRoom != null ? chatRoom.getTranslation() : null,
                    TranslationConfig.config.getHttpHeaders());
            //noinspection unchecked
            translationManager.setRequests(
                    (Map<String, List<String>>) (Map<String, ?>) requests,
                    translationHeaders,
                    colibriSessionManager,
                    meetingId);
        }

        @Override
        public void agentsChanged(@NotNull Map<String, RoomMetadata.Metadata.Agent> agents)
        {
            // Without an agent URL nothing will be allocated, so an agent must not force a bridge either.
            boolean nowHasAgents = AgentConfig.config.getEnabled()
                    && agents.values().stream().anyMatch(RoomMetadata.Metadata.Agent::isRequested);
            boolean wasEmpty = !hasAgents;
            hasAgents = nowHasAgents;

            // Store requests first so the invite below (inits colibri, calls reapply) picks them up.
            agentManager.setRequests(agents, colibriSessionManager, meetingId);

            // Agent added while members waited for min-participants: invite them so a bridge is allocated.
            if (nowHasAgents && wasEmpty && chatRoom != null && chatRoom.getMemberCount() > 0)
            {
                synchronized (participantLock)
                {
                    if (participants.isEmpty())
                    {
                        logger.info("Voice agent added with existing members, starting sessions.");
                        inviteAllChatMembers();
                    }
                }
            }
        }
    }

    /**
     * Listener for events from {@link ColibriSessionManager}.
     */
    private class ColibriSessionManagerListener implements ColibriSessionManager.Listener
    {
        @Override
        public void bridgeCountChanged(int bridgeCount)
        {
            // Update the state in presence.
            setConferenceProperty(
                    ConferenceProperties.KEY_BRIDGE_COUNT,
                    Integer.toString(bridgeCount)
            );
            // A requested agent waits for a session to exist (so it is placed by the humans' region, not jicofo's);
            // the first one has just been created.
            if (bridgeCount > 0)
            {
                agentManager.reapply(colibriSessionManager, meetingId);
            }
        }

        /**
         * The conference started or stopped exporting media via colibri2 connects. A lone participant's session is
         * kept alive while connects exist, so (re)evaluate the single participant timeout.
         */
        @Override
        public void connectsChanged(boolean hasConnects)
        {
            // The events are delivered asynchronously and may be reordered, so do not trust the argument. Instead
            // re-evaluate from the current state: rescheduleSingleParticipantTimeout() cancels any pending timeout
            // and only arms a new one if there are no connects now.
            if (!started.get())
            {
                return;
            }
            synchronized (participantLock)
            {
                if (participants.size() == 1)
                {
                    rescheduleSingleParticipantTimeout();
                }
            }
        }

        /**
         * Bridge selection failed, update jicofo's presence in the room to reflect it.
         */
        @Override
        public void bridgeSelectionFailed()
        {
            ChatRoom chatRoom = getChatRoom();
            if (chatRoom != null)
            {
                chatRoom.addPresenceExtensionIfMissing(new BridgeNotAvailablePacketExt());
            }
        }

        /**
         * Bridge selection was successful, update jicofo's presence in the room to reflect it.
         */
        @Override
        public void bridgeSelectionSucceeded()
        {
            // Remove "bridge not available" from Jicofo's presence
            ChatRoom chatRoom = JitsiMeetConferenceImpl.this.chatRoom;
            if (chatRoom != null)
            {
                // Remove any "bridge not available" extensions.
                chatRoom.removePresenceExtensions(e -> e instanceof BridgeNotAvailablePacketExt);
            }
        }

        @Override
        public void bridgeRemoved(@NotNull Bridge bridge, @NotNull List<String> participantIds)
        {
            ConferenceMetrics.bridgesRemoved.inc();
            logger.info("Bridge " + bridge + " was removed from the conference. Re-inviting its participants: "
                    + participantIds);
            reInviteParticipantsById(participantIds);
        }

        @Override
        public void translatorConnectMoved()
        {
            // Another bridge injects the synthetic translation sources now. The translation manager sees the new
            // count of moves and gives the sources new SSRCs.
            translationManager.reapply(colibriSessionManager, meetingId);
        }

        @Override
        public void endpointRemoved(@NotNull String endpointId)
        {
            logger.info("Endpoint " + endpointId + " was removed from the conference. Re-inviting participant.");
            reInviteParticipantsById(Collections.singletonList(endpointId), false);
        }

        @Override
        public void endpointIceRestarted(
                @NotNull String endpointId,
                @NotNull IceUdpTransportPacketExtension transport)
        {
            Participant participant = null;
            synchronized (participantLock)
            {
                for (Participant p : participants.values())
                {
                    if (endpointId.equals(p.getEndpointId()))
                    {
                        participant = p;
                        break;
                    }
                }
            }

            if (participant == null)
            {
                logger.warn("ICE restart: can not signal the bridge's transport, no participant for " + endpointId);
                IceRestartMetrics.failed.inc();
                return;
            }

            JingleSession jingleSession = participant.getJingleSession();
            if (jingleSession == null)
            {
                logger.warn("ICE restart: can not signal the bridge's transport, no Jingle session for " + endpointId);
                IceRestartMetrics.failed.inc();
                return;
            }

            logger.info("ICE restart: relaying the bridge's transport to " + endpointId
                    + ", generation=" + transport.getIceGeneration());
            jingleSession.sendTransportInfo(transport);
            IceRestartMetrics.relayed.inc();
        }

        @Override
        public void endpointIceRestartFailed(@NotNull String endpointId)
        {
            // The participant asked for an in-place ICE restart and the bridge declined it, so nothing will be
            // signalled back and the participant would sit on a broken connection until its own timeout. Recover
            // it the way it would have been recovered if it had never asked: a full re-invite.
            //
            // As in iceRestart(), Bridge.endpointRequestedRestart() is intentionally not called - the bridge
            // declining a restart (typically because the feature is disabled on it) is not evidence that it is
            // failing ICE, and counting it would feed the bridge-selection penalty.
            logger.info("ICE restart: the bridge did not restart ICE for " + endpointId
                    + ", re-inviting the participant.");
            // The session manager has already removed the endpoint, so the re-invite allocates a new one.
            // moveEndpoint() does the same removal before it re-invites. The session manager does the removal under
            // its lock, and only if the allocation is still current. As in endpointRemoved(), do not update the
            // participant: it has no allocation, and the removal already expired it on the relays.
            reInviteParticipantsById(Collections.singletonList(endpointId), false);
        }
    }

    public static class SenderCountExceededException extends Exception
    {
        SenderCountExceededException(String message)
        {
            super(message);
        }
    }

    static class InvalidBridgeSessionIdException extends Exception
    {
        InvalidBridgeSessionIdException(String message)
        {
            super(message);
        }
    }
}
