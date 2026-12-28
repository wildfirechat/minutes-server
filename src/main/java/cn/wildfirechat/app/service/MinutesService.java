package cn.wildfirechat.app.service;

import cn.wildfirechat.app.call.CallService;
import cn.wildfirechat.app.dto.ErrorCode;
import cn.wildfirechat.app.dto.minutes.MinutesStatusResponse;
import cn.wildfirechat.app.dto.minutes.StartMinutesRequest;
import cn.wildfirechat.app.entity.MeetingSummary;
import cn.wildfirechat.app.exception.BizException;
import cn.wildfirechat.app.repository.ConferenceParticipantRepository;
import cn.wildfirechat.app.repository.MeetingSummaryRepository;
import cn.wildfirechat.app.repository.TranscriptionRecordRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Collections;
import java.util.Optional;

/**
 * 客户端侧会议纪要能力。
 *
 * 开启纪要复用 {@link CallService#joinConference}，与 IM 推送会议通知（消息类型 408）
 * 后的处理完全一致：同样的入会参数、同样的音频送 ASR、同样的参会人记录与结束总结。
 * 唯一区别只是触发源从消息回调变成了客户端 HTTP 调用。
 */
@Service
public class MinutesService {
    private static final Logger LOG = LoggerFactory.getLogger(MinutesService.class);

    @Autowired
    private CallService callService;

    @Autowired
    private ConferenceParticipantRepository conferenceParticipantRepository;

    @Autowired
    private MeetingSummaryRepository meetingSummaryRepository;

    @Autowired
    private TranscriptionRecordRepository transcriptionRecordRepository;

    /**
     * 开启会议纪要。
     *
     * 幂等：会议已在纪要中，或该会议已经跑过一次纪要（有参会人记录 / 已有总结），
     * 都直接返回当前状态成功，不重复入会。
     */
    public MinutesStatusResponse start(StartMinutesRequest request, String userId) {
        String conferenceId = request == null ? null : request.getConferenceId();
        if (!StringUtils.hasText(conferenceId)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少conferenceId");
        }
        conferenceId = conferenceId.trim();

        if (hasRunBefore(conferenceId)) {
            LOG.info("Minutes for conference {} already started or finished, skip join. requestedBy={}",
                    conferenceId, userId);
            return buildStatus(conferenceId);
        }

        CallService.JoinResult result = callService.joinConference(
                conferenceId, request.getPin(), request.isAdvanced(), userId);

        if (result == CallService.JoinResult.FAILED) {
            throw new BizException(ErrorCode.MINUTES_START_FAILED, "发起加入会议失败，请稍后重试");
        }

        return buildStatus(conferenceId);
    }

    /**
     * 查询会议纪要状态，用于判断机器人是否已加入会议。
     */
    public MinutesStatusResponse status(String conferenceId) {
        if (!StringUtils.hasText(conferenceId)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少conferenceId");
        }
        return buildStatus(conferenceId.trim());
    }

    /**
     * 该会议是否已进入过纪要流程。
     *
     * 判定依据（任一成立）：
     *  1. 内存中会话仍在进行；
     *  2. 已生成会议总结；
     *  3. 已有参会人记录（机器人在会中观测到过人，说明入过会）。
     */
    private boolean hasRunBefore(String conferenceId) {
        if (callService.isLive(conferenceId)) {
            return true;
        }
        try {
            if (meetingSummaryRepository.findByConferenceId(conferenceId).isPresent()) {
                return true;
            }
            return conferenceParticipantRepository.existsByConferenceId(conferenceId);
        } catch (Exception e) {
            // 查询异常时按未运行过处理，交给 joinConference 的原子占位兜底防重
            LOG.warn("Failed to check minutes history for conference {}", conferenceId, e);
            return false;
        }
    }

    /**
     * 组装状态。
     *
     * 优先级：内存中的实时会话 > 数据库中的历史记录，保证「进行中」永远比
     * 「已结束」优先，避免同一会议ID复用场景下状态错乱。
     */
    private MinutesStatusResponse buildStatus(String conferenceId) {
        MinutesStatusResponse response = new MinutesStatusResponse();
        response.setConferenceId(conferenceId);

        CallService.LiveSession live = callService.getLiveSession(conferenceId);
        if (live != null) {
            boolean connected = callService.isConnected(conferenceId);
            response.setPhase(connected
                    ? MinutesStatusResponse.Phase.JOINED
                    : MinutesStatusResponse.Phase.JOINING);
            response.setJoined(connected);
            response.setStartedAt(live.getStartedAt());
            response.setParticipants(callService.getLiveParticipants(conferenceId));
            response.setTranscriptionCount(safeCount(conferenceId));
            // 进行中尚未生成总结
            response.setHasSummary(false);
            return response;
        }

        Optional<MeetingSummary> summary = meetingSummaryRepository.findByConferenceId(conferenceId);
        boolean hasParticipants = conferenceParticipantRepository.existsByConferenceId(conferenceId);

        if (summary.isPresent() || hasParticipants) {
            response.setPhase(MinutesStatusResponse.Phase.ENDED);
            response.setJoined(false);
            response.setHasSummary(summary.isPresent());
            response.setEndedAt(summary.map(MeetingSummary::getCreatedAt)
                    .map(java.util.Date::getTime)
                    .orElse(null));
            response.setTranscriptionCount(safeCount(conferenceId));
            response.setParticipants(Collections.emptyList());
            return response;
        }

        response.setPhase(MinutesStatusResponse.Phase.NOT_STARTED);
        response.setJoined(false);
        response.setHasSummary(false);
        response.setTranscriptionCount(0L);
        response.setParticipants(Collections.emptyList());
        return response;
    }

    private long safeCount(String conferenceId) {
        try {
            return transcriptionRecordRepository.countByConferenceId(conferenceId);
        } catch (Exception e) {
            LOG.warn("Failed to count transcriptions for conference {}", conferenceId, e);
            return 0L;
        }
    }
}
