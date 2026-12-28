package cn.wildfirechat.app.controller;

import cn.wildfirechat.app.dto.Result;
import cn.wildfirechat.app.dto.minutes.MinutesStatusResponse;
import cn.wildfirechat.app.dto.minutes.StartMinutesRequest;
import cn.wildfirechat.app.filter.AuthFilter;
import cn.wildfirechat.app.service.MinutesService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;

/**
 * 客户端侧会议纪要接口。
 *
 * 鉴权沿用 {@link AuthFilter}：请求需带 authToken 请求头（或 minutes_session Cookie /
 * authCode 请求头），过滤器解析出的 userId 写入 request attribute。
 */
@RestController
@RequestMapping("/api/minutes")
@CrossOrigin(origins = "*", allowedHeaders = "*", exposedHeaders = "authToken")
public class MinutesController {
    private static final Logger LOG = LoggerFactory.getLogger(MinutesController.class);

    @Autowired
    private MinutesService minutesService;

    /**
     * 开启会议纪要。
     *
     * 与收到会议通知后的处理完全一致：机器人入会、实时音频送 ASR、参会人记录、
     * 结束后校正总结并按参会人私聊发送纪要。
     *
     * 幂等：已开启或已结束时直接返回当前状态成功，不会重复入会。
     */
    @PostMapping("/start")
    public Result<MinutesStatusResponse> start(@RequestBody StartMinutesRequest request,
                                                HttpServletRequest httpRequest) {
        String userId = (String) httpRequest.getAttribute(AuthFilter.USER_ID_KEY);
        LOG.info("Start minutes, conferenceId={}, userId={}",
                request == null ? null : request.getConferenceId(), userId);
        return Result.success(minutesService.start(request, userId));
    }

    /**
     * 查询会议纪要状态，用于判断机器人是否已加入会议。
     */
    @PostMapping("/status")
    public Result<MinutesStatusResponse> status(@RequestBody StartMinutesRequest request) {
        String conferenceId = request == null ? null : request.getConferenceId();
        return Result.success(minutesService.status(conferenceId));
    }

    /**
     * 关闭会议纪要，即机器人退会。
     *
     * 会立即生成纪要并发送给参会人，关闭后该会议无法再次开启纪要。
     * 幂等：本就不在纪要中时直接返回当前状态成功。
     */
    @PostMapping("/stop")
    public Result<MinutesStatusResponse> stop(@RequestBody StartMinutesRequest request, HttpServletRequest httpRequest) {
        String userId = (String) httpRequest.getAttribute(AuthFilter.USER_ID_KEY);
        LOG.info("Stop minutes, conferenceId={}, userId={}",
                request == null ? null : request.getConferenceId(), userId);
        return Result.success(minutesService.stop(request == null ? null : request.getConferenceId(), userId));
    }
}
