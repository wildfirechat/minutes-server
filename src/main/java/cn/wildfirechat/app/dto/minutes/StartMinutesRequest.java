package cn.wildfirechat.app.dto.minutes;

/**
 * 开启会议纪要请求体。
 */
public class StartMinutesRequest {

    /** 会议ID，即会议邀请消息里的 callId */
    private String conferenceId;

    /** 会议PIN码；无PIN的会议可不传 */
    private String pin;

    /** 是否高级版音视频；不传默认 false */
    private Boolean advanced;

    public String getConferenceId() {
        return conferenceId;
    }

    public void setConferenceId(String conferenceId) {
        this.conferenceId = conferenceId;
    }

    public String getPin() {
        return pin;
    }

    public void setPin(String pin) {
        this.pin = pin;
    }

    public Boolean getAdvanced() {
        return advanced;
    }

    public void setAdvanced(Boolean advanced) {
        this.advanced = advanced;
    }

    /** advanced 为 null 时按 false 处理 */
    public boolean isAdvanced() {
        return advanced != null && advanced;
    }
}
