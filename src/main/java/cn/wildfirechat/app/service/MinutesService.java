package cn.wildfirechat.app.service;

import cn.wildfirechat.app.call.CallService;
import cn.wildfirechat.app.dto.ErrorCode;
import cn.wildfirechat.app.dto.minutes.MinutesStatusResponse;
import cn.wildfirechat.app.dto.minutes.StartMinutesRequest;
import cn.wildfirechat.app.entity.MeetingSummary;
import cn.wildfirechat.app.exception.BizException;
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
    private OwnerCheckService ownerCheckService;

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

        // 仅主持人：服务端兜底校验（客户端也会隐藏入口，这里是防绕过）
        if (!ownerCheckService.isOwner(conferenceId, userId)) {
            throw new BizException(ErrorCode.PERMISSION_DENIED, "仅会议主持人可开启会议纪要");
        }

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
     * 关闭会议纪要，即机器人退会。
     *
     * 只停止转写与参会人记录，**不生成纪要**；之后可以再次调用 start 重新开启。
     * 只有机器人一直留到会议自然结束，才会生成并发送纪要。
     *
     * 幂等：本就不在纪要中时直接返回当前状态成功。
     */
    public MinutesStatusResponse stop(String conferenceId, String userId) {
        if (!StringUtils.hasText(conferenceId)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少conferenceId");
        }
        String id = conferenceId.trim();

        // 仅主持人：与 start 同一套兜底校验
        if (!ownerCheckService.isOwner(id, userId)) {
            throw new BizException(ErrorCode.PERMISSION_DENIED, "仅会议主持人可关闭会议纪要");
        }

        if (!callService.isLive(id)) {
            LOG.info("Minutes for conference {} is not running, nothing to stop", id);
            return buildStatus(id);
        }

        // generateSummary=false：关闭只停止转写，不出纪要
        boolean left = callService.leaveSession(id, false);
        if (!left) {
            throw new BizException(ErrorCode.MINUTES_STOP_FAILED, "关闭会议纪要失败，请稍后重试");
        }
        LOG.info("Minutes for conference {} stopped by request", id);
        return buildStatus(id);
    }

    /**
     * 该会议是否已有纪要，不能再次开启。
     *
     * 只以「已生成纪要」为准：纪要一旦产生，说明会议已结束（机器人留到了最后），
     * 再开启没有意义。主动关闭纪要不会产生纪要，因此允许重新开启。
     */
    private boolean hasRunBefore(String conferenceId) {
        if (callService.isLive(conferenceId)) {
            return true;
        }
        try {
            return meetingSummaryRepository.findByConferenceId(conferenceId).isPresent();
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

        // 只有「已生成纪要」才算真正结束。
        // 主动关闭纪要不会产生纪要，此时视为未开启，允许再次 start。
        if (summary.isPresent()) {
            response.setPhase(MinutesStatusResponse.Phase.ENDED);
            response.setJoined(false);
            response.setHasSummary(true);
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
        response.setTranscriptionCount(safeCount(conferenceId));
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
