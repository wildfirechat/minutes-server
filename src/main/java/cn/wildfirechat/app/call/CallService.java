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
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.StringUtils;

import javax.annotation.PostConstruct;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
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

    private final Set<String> sessionMap = new ConcurrentSkipListSet<>();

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
        sessionMap.add(callSession.getCallId());
        //单聊通话的会话target就是对方用户ID，先记录一份；群通话的参会人员由onParticipantJoined/onParticipantConnected回调记录
        if (conversation != null && conversation.getType() == ProtoConstants.ConversationType.ConversationType_Private) {
            recordParticipant(callSession.getCallId(), conversation.getTarget());
        }
        callSession.answer(true, sendOnly);
    }


    public void joinConference(String conferenceId, String pin, boolean advance) {
        if(sessionMap.contains(conferenceId)) {
            return;
        }

        Conversation conversation = new Conversation(2, conferenceId, 0);
        //新版接口参数为(conferenceId, pin, audience, webinarAudio, sendOnly, ...)，已移除advanceEngine参数（新版SDK自动判断会议引擎类型）
        //会议纪要按参会人员私聊发送，CallCallback的conversation传null
        CallSession callSession = avEngineKit.joinConference(conferenceId, pin, true, true, sendOnly, new AsrAudioDevice(conversation, conferenceId, robotImId, robotService, transcriptionRecordRepository, mWebsocketUrl, executor), new CallCallback(conferenceId, null), 0, null);
        sessionMap.add(conferenceId);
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
            sessionMap.remove(id);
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
