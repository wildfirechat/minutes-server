package cn.wildfirechat.app.call;

import cn.wildfirechat.*;

import cn.wildfirechat.app.entity.ConferenceParticipant;
import cn.wildfirechat.app.llm.MeetingSummaryService;
import cn.wildfirechat.app.repository.ConferenceParticipantRepository;
import cn.wildfirechat.app.repository.TranscriptionRecordRepository;
import cn.wildfirechat.pojos.Conversation;
import cn.wildfirechat.pojos.OutputMessageData;
import cn.wildfirechat.proto.ProtoConstants;
import cn.wildfirechat.sdk.RobotService;
import cn.wildfirechat.sdk.model.IMResult;
import dev.onvoid.webrtc.media.video.VideoTrack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.StringUtils;

import javax.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

@org.springframework.stereotype.Service
public class CallService {
    private static final Logger LOG = LoggerFactory.getLogger(CallService.class);
    @Value("${robot.im_id}")
    private String robotImId;

    @Value("${asr.ws.url}")
    private String mWebsocketUrl;

    @Value("${janus.ip.replace.map:}")
    private String janusIpReplaceMap;

    //是否只发送音视频，不接收对方的音视频流（仅对高级版音视频有效），true为只发不收。
    //会议纪要机器人需要接收音频做转写，默认false。
    @Value("${call.send.only:false}")
    private boolean sendOnly;

    @Autowired
    private TranscriptionRecordRepository transcriptionRecordRepository;

    @Autowired
    private ConferenceParticipantRepository conferenceParticipantRepository;

    @Autowired
    private MeetingSummaryService meetingSummaryService;

    @Autowired
    private RobotService robotService;

    private RobotSignalServer robotSignalServer;

    @Autowired
    @Qualifier("asyncExecutor")
    private Executor executor;

    /**
     * 正在进行的会话（会议或通话），key 为会议ID / 通话ID。
     *
     * 同时记录发起方与连通状态，供客户端「是否已加入」查询使用。
     * 使用 putIfAbsent 做原子占位，避免并发触发（HTTP 接口重试/双击）时重复入会。
     */
    private final Map<String, LiveSession> liveSessions = new ConcurrentHashMap<>();

    /** 发起加入会议的结果 */
    public enum JoinResult {
        /** 本次真正发起了入会 */
        JOINED_NOW,
        /** 已在进行中，未重复入会 */
        ALREADY_RUNNING,
        /** 发起失败 */
        FAILED
    }

    /** 一次会议/通话会话的内存态 */
    public static class LiveSession {
        private final String id;
        /** true=会议，false=通话 */
        private final boolean conference;
        /** 发起者 IM userId；由会议通知触发时为 null */
        private final String startedBy;
        private final long startedAt;
        private volatile boolean connected;
        /**
         * 是否抑制结束时的纪要生成。
         *
         * 客户端主动「关闭纪要」时置为 true：机器人退会但不出纪要，之后可以重新开启；
         * 只有机器人一直留到会议自然结束，才会生成并发送纪要。
         */
        private volatile boolean suppressSummary;

        LiveSession(String id, boolean conference, String startedBy, long startedAt) {
            this.id = id;
            this.conference = conference;
            this.startedBy = startedBy;
            this.startedAt = startedAt;
        }

        public String getId() {
            return id;
        }

        public boolean isConference() {
            return conference;
        }

        public String getStartedBy() {
            return startedBy;
        }

        public long getStartedAt() {
            return startedAt;
        }

        public boolean isConnected() {
            return connected;
        }

        void setConnected(boolean connected) {
            this.connected = connected;
        }

        public boolean isSuppressSummary() {
            return suppressSummary;
        }

        void setSuppressSummary(boolean suppressSummary) {
            this.suppressSummary = suppressSummary;
        }
    }

    //新版avenginekit不再使用单例，每个机器人/终端一个引擎实例，实例数量不受限制
    private AVEngineKit avEngineKit;

    @PostConstruct
    private void init() {
        this.robotSignalServer = new RobotSignalServer(robotService);
        //1. 初始化音视频SDK
        avEngineKit = new AVEngineKit();
        avEngineKit.init(robotImId, robotSignalServer, this::onReceiveCall);

        //2. 设置Janus公网IP到内网IP的替换映射（全局生效，只需设置一次）
        if (StringUtils.hasText(janusIpReplaceMap)) {
            Map<String, String> ipReplaceMap = new HashMap<>();
            String[] pairs = janusIpReplaceMap.split(",");
            for (String pair : pairs) {
                String[] parts = pair.split(":");
                if (parts.length == 2) {
                    ipReplaceMap.put(parts[0].trim(), parts[1].trim());
                }
            }
            if (!ipReplaceMap.isEmpty()) {
                AVEngineKit.setRemoteSdpIpReplaceMap(ipReplaceMap);
                LOG.info("Set Janus remote SDP IP replace map: {}", ipReplaceMap);
            }
        }

        //3. 打开webrtc的日志，一般不用打开，除非出现问题需要debug（全局生效）
//        AVEngineKit.enableWebRTCLog();
    }

    /**
     * 收到来电（单聊通话、多人通话，以及被拉入通话）时接听，并开始录音转写。
     * 通话过程中不发送任何消息，通话结束后再校正、总结，并把纪要发送到该通话对应的会话。
     */
    private void onReceiveCall(CallSession callSession) {
        Conversation conversation = callSession.getConversation();
        //通话场景只记录转写内容，不发送实时转写消息
        callSession.setAudioDevice(new AsrAudioDevice(conversation, callSession.getCallId(), robotImId, robotService, transcriptionRecordRepository, mWebsocketUrl, executor, false));
        callSession.setEventCallback(new CallCallback(callSession.getCallId(), conversation));
        callSession.setWebinarAudio(true);
        liveSessions.put(callSession.getCallId(), new LiveSession(callSession.getCallId(), false, null, System.currentTimeMillis()));
        //单聊通话的会话target就是对方用户ID，先记录一份；群通话的参会人员由onParticipantJoined/onParticipantConnected回调记录
        if (conversation != null && conversation.getType() == ProtoConstants.ConversationType.ConversationType_Private) {
            recordParticipant(callSession.getCallId(), conversation.getTarget());
        }
        callSession.answer(true, sendOnly);
    }


    /**
     * 加入会议并开始实时转写。收到会议通知（IM 消息类型 408）时走这里。
     * 保持原有签名，供消息回调路径复用。
     */
    public JoinResult joinConference(String conferenceId, String pin, boolean advance) {
        return joinConference(conferenceId, pin, advance, null);
    }

    /**
     * 加入会议并开始实时转写。
     *
     * @param conferenceId 会议ID
     * @param pin          会议PIN码，无PIN的会议传 null/空
     * @param advance      是否高级版音视频（新版SDK自动判断引擎类型，此参数保留兼容）
     * @param startedBy    发起者 IM userId；由会议通知触发时传 null
     * @return 本次是否真正发起了入会
     */
    public JoinResult joinConference(String conferenceId, String pin, boolean advance, String startedBy) {
        if (conferenceId == null || conferenceId.isEmpty()) {
            return JoinResult.FAILED;
        }

        // 原子占位：并发调用时只有一个线程能进入，其余直接返回已在进行中，避免重复入会
        LiveSession session = new LiveSession(conferenceId, true, startedBy, System.currentTimeMillis());
        if (liveSessions.putIfAbsent(conferenceId, session) != null) {
            LOG.info("Conference {} is already running, skip duplicate join", conferenceId);
            return JoinResult.ALREADY_RUNNING;
        }

        try {
            Conversation conversation = new Conversation(2, conferenceId, 0);
            //新版接口参数为(conferenceId, pin, audience, webinarAudio, sendOnly, ...)，已移除advanceEngine参数（新版SDK自动判断会议引擎类型）
            //会议纪要按参会人员私聊发送，CallCallback的conversation传null
            avEngineKit.joinConference(conferenceId, pin, true, true, sendOnly, new AsrAudioDevice(conversation, conferenceId, robotImId, robotService, transcriptionRecordRepository, mWebsocketUrl, executor), new CallCallback(conferenceId, null), 0, null);
            LOG.info("Join conference {} initiated, startedBy={}", conferenceId, startedBy);
            return JoinResult.JOINED_NOW;
        } catch (Exception e) {
            // 发起失败要释放占位，否则后续重试会被误判为「已在进行中」
            liveSessions.remove(conferenceId, session);
            LOG.error("Failed to join conference {}", conferenceId, e);
            return JoinResult.FAILED;
        }
    }

    /** 指定会议/通话当前是否在进行中（已发起且未结束） */
    public boolean isLive(String id) {
        return id != null && liveSessions.containsKey(id);
    }

    /** 获取进行中会话的内存态，不在进行中返回 null */
    public LiveSession getLiveSession(String id) {
        return id == null ? null : liveSessions.get(id);
    }

    /**
     * 会话是否已连通。内存标记为连通时直接返回；否则回查 SDK 的实时会话状态，
     * 避免 onCallStateUpdated 回调缺失导致状态永远停在「连接中」。
     */
    public boolean isConnected(String id) {
        LiveSession live = getLiveSession(id);
        if (live == null) {
            return false;
        }
        if (live.isConnected()) {
            return true;
        }
        try {
            for (CallSession session : avEngineKit.getAllSessions()) {
                if (session != null && id.equals(session.getCallId())
                        && session.getCallState() == CallState.kWFAVEngineStateConnected) {
                    live.setConnected(true);
                    return true;
                }
            }
        } catch (Exception e) {
            LOG.warn("Failed to query SDK session state for {}", id, e);
        }
        return false;
    }

    /** 获取进行中会议的实时参会人列表（不含机器人自身）；查询失败返回空列表 */
    public List<String> getLiveParticipants(String id) {
        if (!isLive(id)) {
            return Collections.emptyList();
        }
        try {
            for (CallSession session : avEngineKit.getAllSessions()) {
                if (session != null && id.equals(session.getCallId())) {
                    Collection<String> participants = session.getParticipants();
                    if (participants != null && !participants.isEmpty()) {
                        return new ArrayList<>(participants);
                    }
                    break;
                }
            }
        } catch (Exception e) {
            LOG.warn("Failed to query participants for {}", id, e);
        }
        return Collections.emptyList();
    }

    /**
     * 主动结束指定会议/通话的会话，即机器人退会。
     *
     * @param id             会议/通话 ID
     * @param generateSummary 退会时是否生成并发送纪要。
     *                        客户端「关闭纪要」传 false —— 只停止转写，不出纪要，之后可以重新开启；
     *                        传 true 时语义等同会议自然结束。
     * @return true 表示已向 SDK 发起退会；false 表示当前不在会中或发起失败
     */
    public boolean leaveSession(String id, boolean generateSummary) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        LiveSession live = liveSessions.get(id);
        if (live == null) {
            return false;
        }
        // 必须在 endCall 之前置位：onCallEnd 可能在 endCall 内同步触发
        live.setSuppressSummary(!generateSummary);
        try {
            for (CallSession session : avEngineKit.getAllSessions()) {
                if (session != null && id.equals(session.getCallId())) {
                    LOG.info("Leave session {}, generateSummary={}", id, generateSummary);
                    session.endCall();
                    return true;
                }
            }
            // SDK 里已找不到对应会话，清掉内存残留，避免状态一直卡在「进行中」
            liveSessions.remove(id, live);
            LOG.warn("No SDK session found for {}, cleaned stale live state", id);
            return false;
        } catch (Exception e) {
            LOG.error("Failed to leave session {}", id, e);
            return false;
        }
    }

    private class CallCallback implements CallEventCallback {
        /** 会议ID或者通话ID */
        private final String id;
        /** 通话对应的会话；会议纪要按参会人员私聊发送，所以会议场景为null */
        private final Conversation conversation;

        public CallCallback(String id, Conversation conversation) {
            this.id = id;
            this.conversation = conversation;
        }

        @Override
        public void onCallStateUpdated(CallSession callSession, CallState state) {
            LiveSession live = liveSessions.get(id);
            if (live == null) {
                return;
            }
            if (state == CallState.kWFAVEngineStateConnected) {
                live.setConnected(true);
                LOG.info("Session {} connected", id);
            }
        }

        @Override
        public void onParticipantJoined(CallSession callSession, String userId) {
            recordParticipant(id, userId);
        }

        @Override
        public void onParticipantConnected(CallSession callSession, String userId) {
            recordParticipant(id, userId);
        }

        @Override
        public void onReceiveRemoteVideoTrack(CallSession callSession, String userId, VideoTrack videoTrack) {

        }

        @Override
        public void onParticipantLeft(CallSession callSession, String userId, CallEndReason reason) {
            if(callSession.getParticipants().isEmpty()) {
                callSession.endCall();
            }
        }

        @Override
        public void onCallEnd(CallSession callSession, CallEndReason endReason) {
            LiveSession live = liveSessions.remove(id);
            // 客户端主动关闭纪要时只停止转写，不生成纪要；之后可以重新开启。
            // 只有机器人一直留到会议结束时才产生纪要。
            if (live != null && live.isSuppressSummary()) {
                LOG.info("Session {} ended by intentional stop, skip summary", id);
                return;
            }
            if (conversation == null) {
                //会议：校正、总结后按参会人员私聊发送纪要
                meetingSummaryService.generateAndSendSummary(id, robotImId);
            } else {
                //通话：校正、总结后发送纪要到通话对应的会话
                meetingSummaryService.generateAndSendCallSummary(id, robotImId, conversation);
            }
        }
    };

    private static final String SCREEN_SHARING_PREFIX = "screen_sharing_";

    private String extractRealUserId(String userId) {
        if (userId != null && userId.startsWith(SCREEN_SHARING_PREFIX)) {
            return userId.substring(SCREEN_SHARING_PREFIX.length());
        }
        return userId;
    }

    private void recordParticipant(String conferenceId, String userId) {
        if (conferenceParticipantRepository == null || StringUtils.isEmpty(userId)) {
            return;
        }
        try {
            String realUserId = extractRealUserId(userId);
            boolean hasPermission = checkParticipantPermission(realUserId);

            Optional<ConferenceParticipant> existing = conferenceParticipantRepository.findFirstByConferenceIdAndUserId(conferenceId, realUserId);
            ConferenceParticipant participant;
            if (existing.isPresent()) {
                participant = existing.get();
                participant.setHasPermission(hasPermission);
                participant.setJoinedAt(new Date());
                LOG.info("Updated participant conferenceId={}, userId={}, realUserId={}, hasPermission={}", conferenceId, userId, realUserId, hasPermission);
            } else {
                participant = new ConferenceParticipant();
                participant.setConferenceId(conferenceId);
                participant.setUserId(realUserId);
                participant.setHasPermission(hasPermission);
                participant.setJoinedAt(new Date());
                LOG.info("Recorded new participant conferenceId={}, userId={}, realUserId={}, hasPermission={}", conferenceId, userId, realUserId, hasPermission);
            }
            conferenceParticipantRepository.save(participant);
        } catch (Exception e) {
            LOG.error("Failed to record participant", e);
        }
    }

    private boolean checkParticipantPermission(String userId) {
        try {
            IMResult<cn.wildfirechat.pojos.InputOutputUserInfo> imResult = robotService.getUserInfo(userId);
            if (imResult != null && imResult.getErrorCode() == cn.wildfirechat.common.ErrorCode.ERROR_CODE_SUCCESS) {
                return imResult.getResult() != null;
            }
        } catch (Exception e) {
            LOG.error("Failed to check participant permission for userId: {}", userId, e);
        }
        return false;
    }

    public void onConferenceEvent(String event) {
        avEngineKit.onConferenceEvent(event);
    }

    public void onReceiveMessage(OutputMessageData messageData) {
        avEngineKit.onReceiveCallMessage(messageData);
    }
}
