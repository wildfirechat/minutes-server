package cn.wildfirechat.app.dto.minutes;

import java.util.List;

/**
 * 会议纪要状态响应。开启接口与查询接口复用同一结构。
 */
public class MinutesStatusResponse {

    /** 纪要阶段 */
    public enum Phase {
        /** 从未开启过 */
        NOT_STARTED,
        /** 已发起加入，尚未连通 */
        JOINING,
        /** 已入会，正在转写 */
        JOINED,
        /** 已结束 */
        ENDED
    }

    private String conferenceId;

    /** 机器人当前是否在会中（正在转写）。客户端判断按钮态用这个字段即可 */
    private boolean joined;

    /** 细粒度阶段，取值见 {@link Phase} */
    private String phase;

    /** 是否已生成会议纪要（phase=ENDED 时有意义） */
    private boolean hasSummary;

    /** 本次纪要发起时间（毫秒），未开启过为 null */
    private Long startedAt;

    /** 纪要结束时间（毫秒），未结束为 null */
    private Long endedAt;

    /** 转写条数 */
    private long transcriptionCount;

    /** 实时参会人列表（不含机器人）；非进行中为空列表 */
    private List<String> participants;

    public String getConferenceId() {
        return conferenceId;
    }

    public void setConferenceId(String conferenceId) {
        this.conferenceId = conferenceId;
    }

    public boolean isJoined() {
        return joined;
    }

    public void setJoined(boolean joined) {
        this.joined = joined;
    }

    public String getPhase() {
        return phase;
    }

    public void setPhase(Phase phase) {
        this.phase = phase == null ? null : phase.name();
    }

    public boolean isHasSummary() {
        return hasSummary;
    }

    public void setHasSummary(boolean hasSummary) {
        this.hasSummary = hasSummary;
    }

    public Long getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Long startedAt) {
        this.startedAt = startedAt;
    }

    public Long getEndedAt() {
        return endedAt;
    }

    public void setEndedAt(Long endedAt) {
        this.endedAt = endedAt;
    }

    public long getTranscriptionCount() {
        return transcriptionCount;
    }

    public void setTranscriptionCount(long transcriptionCount) {
        this.transcriptionCount = transcriptionCount;
    }

    public List<String> getParticipants() {
        return participants;
    }

    public void setParticipants(List<String> participants) {
        this.participants = participants;
    }
}
