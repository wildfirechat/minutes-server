package cn.wildfirechat.app.llm;

import cn.wildfirechat.app.call.AsrAudioDevice;
import cn.wildfirechat.app.entity.ConferenceParticipant;
import cn.wildfirechat.app.entity.MeetingSummary;
import cn.wildfirechat.app.entity.TranscriptionRecord;
import cn.wildfirechat.app.repository.ConferenceParticipantRepository;
import cn.wildfirechat.app.repository.MeetingSummaryRepository;
import cn.wildfirechat.app.repository.TranscriptionRecordRepository;
import cn.wildfirechat.common.ErrorCode;
import cn.wildfirechat.pojos.Conversation;
import cn.wildfirechat.pojos.InputOutputUserInfo;
import cn.wildfirechat.pojos.MessagePayload;
import cn.wildfirechat.sdk.RobotService;
import cn.wildfirechat.sdk.messagecontent.MeetingMinutesMessageContent;
import cn.wildfirechat.sdk.messagecontent.TranscriptionMessageContent;
import cn.wildfirechat.sdk.model.IMResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class MeetingSummaryService {
    private static final Logger LOG = LoggerFactory.getLogger(MeetingSummaryService.class);
    private static final Pattern CORRECTED_LINE_PATTERN = Pattern.compile("^(\\d+)\\.\\s*\\[(.*?)\\]\\s*(.*)$");
    private static final int BATCH_SIZE = 300;
    private static final long USER_CACHE_EXPIRE_MS = 5 * 60 * 1000;

    private static class UserCacheEntry {
        final String displayName;
        final long expireTime;
        UserCacheEntry(String displayName, long expireTime) {
            this.displayName = displayName;
            this.expireTime = expireTime;
        }
    }

    private final Map<String, UserCacheEntry> userDisplayNameCache = new ConcurrentHashMap<>();

    @Autowired
    private TranscriptionRecordRepository transcriptionRecordRepository;

    @Autowired
    private ConferenceParticipantRepository conferenceParticipantRepository;

    @Autowired
    private LLMService llmService;

    @Autowired
    private MeetingSummaryRepository meetingSummaryRepository;

    @Autowired
    @Qualifier("messageUpdateExecutor")
    private Executor executor;

    @Autowired
    private RobotService robotService;

    /**
     * 会议纪要：校正转写内容并生成纪要，每个参会人员私聊各发一份。
     */
    @Async("asyncExecutor")
    public void generateAndSendSummary(String conferenceId, String robotId) {
        LOG.info("Start generating meeting summary for conferenceId={}", conferenceId);

        try {
            String summary = correctAndSaveSummary(conferenceId);
            if (summary == null) {
                return;
            }

            List<ConferenceParticipant> participants = conferenceParticipantRepository.findByConferenceIdOrderByCreatedAtDesc(conferenceId);
            if (participants == null || participants.isEmpty()) {
                LOG.warn("No participants found for conferenceId={}", conferenceId);
                return;
            }

            List<String> participantUserIds = participants.stream()
                    .map(ConferenceParticipant::getUserId)
                    .distinct()
                    .collect(Collectors.toList());

            for (String userId : participantUserIds) {
                // 会议按参会人员发送，每人一份私聊纪要
                sendSummaryMessage(new Conversation(0, userId, 0), robotId, conferenceId, summary, "userId=" + userId);
            }

            LOG.info("Meeting summary process completed for conferenceId={}", conferenceId);
        } catch (Exception e) {
            LOG.error("Failed to generate meeting summary for conferenceId={}", conferenceId, e);
        }
    }

    /**
     * 通话纪要：校正转写内容并生成纪要，纪要发送到通话对应的会话
     * （单聊通话发到与对方的单聊会话，群通话发到该群会话）。
     */
    @Async("asyncExecutor")
    public void generateAndSendCallSummary(String callId, String robotId, Conversation conversation) {
        LOG.info("Start generating call summary for callId={}", callId);

        try {
            if (conversation == null) {
                LOG.error("Conversation is null, skip call summary for callId={}", callId);
                return;
            }

            String summary = correctAndSaveSummary(callId);
            if (summary == null) {
                return;
            }

            sendSummaryMessage(conversation, robotId, callId, summary, "conversation=" + conversation.getTarget());

            LOG.info("Call summary process completed for callId={}", callId);
        } catch (Exception e) {
            LOG.error("Failed to generate call summary for callId={}", callId, e);
        }
    }

    /**
     * 校正转写内容、生成纪要并入库，返回纪要文本；没有转写内容或生成失败时返回null。
     * 会议和通话共用该流程。
     */
    private String correctAndSaveSummary(String id) throws InterruptedException {
        // 等待通话/会议结束前最后的转写结果落库
        Thread.sleep(3000);

        Pageable checkPageable = PageRequest.of(0, 1, Sort.by("createdAt").ascending());
        Page<TranscriptionRecord> checkPage = transcriptionRecordRepository.findPageByConferenceIdOrderByCreatedAtAsc(id, checkPageable);
        if (!checkPage.hasContent()) {
            LOG.info("No transcription records found for id={}, skip summary", id);
            return null;
        }

        correctTranscriptions(id);

        String summary = generateSummary(id);
        if (summary == null || summary.isEmpty()) {
            LOG.warn("LLM returned empty summary for id={}", id);
            return null;
        }

        try {
            Optional<MeetingSummary> existing = meetingSummaryRepository.findByConferenceId(id);
            MeetingSummary meetingSummary;
            if (existing.isPresent()) {
                meetingSummary = existing.get();
                meetingSummary.setSummary(summary);
                LOG.info("Updated existing summary for id={}", id);
            } else {
                meetingSummary = new MeetingSummary();
                meetingSummary.setConferenceId(id);
                meetingSummary.setSummary(summary);
                LOG.info("Saved new summary for id={}", id);
            }
            meetingSummaryRepository.save(meetingSummary);
        } catch (Exception e) {
            LOG.error("Failed to save summary to database for id={}", id, e);
        }

        return summary;
    }

    private void sendSummaryMessage(Conversation conversation, String robotId, String id, String summary, String targetDesc) {
        try {
            MeetingMinutesMessageContent meetingContent = new MeetingMinutesMessageContent();
            meetingContent.setText("【会议纪要】\n\n" + summary);
            meetingContent.setMeetingId(id);
            meetingContent.setTitle("【会议纪要】");

            IMResult<cn.wildfirechat.pojos.SendMessageResult> result = robotService.sendMessage(robotId, conversation, meetingContent.encode());
            if (result != null && result.getErrorCode() == ErrorCode.ERROR_CODE_SUCCESS) {
                LOG.info("Sent meeting summary to {} for id={}", targetDesc, id);
            } else {
                LOG.error("Failed to send meeting summary to {} for id={}, code={}", targetDesc, id, result != null ? result.getCode() : "null");
            }
        } catch (Exception e) {
            LOG.error("Failed to send meeting summary to {} for id={}", targetDesc, id, e);
        }
    }

    private String generateSummary(String conferenceId) {
        String systemPrompt = "你是一个专业的会议记录整理助手。请根据提供的会议录音转写文本，整理成一份结构化的会议纪要。要求包括：\n" +
                "1. 会议要点总结\n" +
                "2. 待办事项（如果有）\n" +
                "3. 关键决策（如果有）\n" +
                "请使用中文输出，保持简洁明了，避免重复，要根据内容生成，不要推测和演绎。";

        List<String> batchTexts = new ArrayList<>();
        int pageNumber = 0;
        Pageable pageable = PageRequest.of(pageNumber, BATCH_SIZE, Sort.by("createdAt").ascending());
        Page<TranscriptionRecord> recordPage;

        do {
            recordPage = transcriptionRecordRepository.findPageByConferenceIdOrderByCreatedAtAsc(conferenceId, pageable);
            List<TranscriptionRecord> records = recordPage.getContent();
            if (!records.isEmpty()) {
                batchTexts.add(buildTranscript(records));
            }
            pageable = recordPage.nextPageable();
        } while (recordPage.hasNext());

        StringBuilder fullText = new StringBuilder();
        for (String text : batchTexts) {
            fullText.append(text);
        }
        String userPrompt = "请整理以下会议纪要：\n\n" + fullText.toString();

        if (!llmService.isExceedContext(systemPrompt, userPrompt)) {
            return llmService.chat(systemPrompt, userPrompt);
        }

        LOG.info("Transcript too long for conferenceId={}, switch to batch summary mode", conferenceId);
        List<String> partialSummaries = new ArrayList<>();

        for (String batchText : batchTexts) {
            String batchSystem = "你是一个专业的会议记录整理助手。请对以下会议片段整理出要点、待办事项和关键决策。\n" +
                    "请使用中文输出，保持简洁明了，避免重复，要根据内容生成，不要推测和演绎。";
            String batchUser = "请整理以下会议片段：\n\n" + batchText;
            String batchSummary = llmService.chat(batchSystem, batchUser);
            if (batchSummary != null && !batchSummary.isEmpty()) {
                partialSummaries.add(batchSummary);
            }
        }

        if (partialSummaries.isEmpty()) {
            return null;
        }

        StringBuilder summaryBuilder = new StringBuilder();
        for (int i = 0; i < partialSummaries.size(); i++) {
            summaryBuilder.append("--- 第 ").append(i + 1).append(" 段小结 ---\n");
            summaryBuilder.append(partialSummaries.get(i)).append("\n\n");
        }

        String finalSystem = "你是一个专业的会议记录整理助手。请将以下多段会议小结汇总成一份完整的结构化会议纪要，包含：\n" +
                "1. 会议要点总结\n" +
                "2. 待办事项（如果有）\n" +
                "3. 关键决策（如果有）\n" +
                "请使用中文输出，保持简洁明了，避免重复，要根据内容生成，不要推测和演绎。";
        String finalUser = "请将以下小结汇总成完整纪要：\n\n" + summaryBuilder.toString();
        return llmService.chat(finalSystem, finalUser);
    }

    private void correctTranscriptions(String conferenceId) {
        String systemPrompt = "你是一个专业的语音识别文本矫正助手。请对以下语音识别转写文本进行逐条矫正。主要修正：\n" +
                "1. 同音字、错别字\n" +
                "2. 专有名词（人名、公司名、技术术语等）\n" +
                "3. 标点符号和语句通顺性\n" +
                "4. 去除无意义的语气词重复\n\n" +
                "重要要求：请保持原有格式，对每一行分别矫正后按相同编号返回。不要改变编号顺序，也不要合并或拆分行。";

        int totalOffset = 0;
        int pageNumber = 0;
        Pageable pageable = PageRequest.of(pageNumber, BATCH_SIZE, Sort.by("createdAt").ascending());
        Page<TranscriptionRecord> recordPage;

        do {
            recordPage = transcriptionRecordRepository.findPageByConferenceIdOrderByCreatedAtAsc(conferenceId, pageable);
            List<TranscriptionRecord> records = recordPage.getContent();
            if (records.isEmpty()) {
                pageable = recordPage.nextPageable();
                continue;
            }

            String originalText = buildOriginalText(records, totalOffset);

            if (!llmService.isExceedContext(systemPrompt, originalText)) {
                doCorrectBatch(records, totalOffset, systemPrompt, originalText, conferenceId);
            } else {
                LOG.info("Transcription too long for conferenceId={}, switch to batch correction mode, page={}, records={}", conferenceId, pageNumber, records.size());
                for (int i = 0; i < records.size(); i += BATCH_SIZE) {
                    List<TranscriptionRecord> batch = records.subList(i, Math.min(i + BATCH_SIZE, records.size()));
                    String batchText = buildOriginalText(batch, totalOffset + i);
                    doCorrectBatch(batch, totalOffset + i, systemPrompt, batchText, conferenceId);
                }
            }

            totalOffset += records.size();
            pageable = recordPage.nextPageable();
            pageNumber++;
        } while (recordPage.hasNext());
    }

    private static class MessageUpdateTask {
        final long messageId;
        final String correctedContent;
        final Long recordId;
        final String userId;

        MessageUpdateTask(long messageId, String correctedContent, Long recordId, String userId) {
            this.messageId = messageId;
            this.correctedContent = correctedContent;
            this.recordId = recordId;
            this.userId = userId;
        }
    }

    private void doCorrectBatch(List<TranscriptionRecord> records, int offset, String systemPrompt, String originalText, String conferenceId) {
        try {
            String userPrompt = "请矫正以下语音识别文本（保持编号格式返回）：\n\n" + originalText;
            String correctedText = llmService.chat(systemPrompt, userPrompt);
            if (correctedText == null || correctedText.isEmpty()) {
                LOG.warn("LLM returned empty correction for batch offset={}, conferenceId={}", offset, conferenceId);
                return;
            }

            int matchedCount = 0;
            List<MessageUpdateTask> updateTasks = new ArrayList<>();
            String[] lines = correctedText.split("\n");
            for (String line : lines) {
                Matcher matcher = CORRECTED_LINE_PATTERN.matcher(line.trim());
                if (matcher.matches()) {
                    int globalIndex = Integer.parseInt(matcher.group(1)) - 1;
                    int localIndex = globalIndex - offset;
                    String correctedContent = matcher.group(3).trim();
                    if (localIndex >= 0 && localIndex < records.size()) {
                        TranscriptionRecord record = records.get(localIndex);
                        record.setCorrectedContent(correctedContent);
                        matchedCount++;

                        if (robotService != null && record.getMessageId() != null && record.getMessageId() > 0) {
                            updateTasks.add(new MessageUpdateTask(record.getMessageId(), correctedContent, record.getId(), record.getUserId()));
                        }
                    }
                }
            }

            transcriptionRecordRepository.saveAll(records);
            LOG.info("Transcription correction completed for batch offset={}, conferenceId={}, matched={}/{}",
                    offset, conferenceId, matchedCount, records.size());
        } catch (Exception e) {
            LOG.error("Failed to correct transcriptions for batch offset={}, conferenceId={}", offset, conferenceId, e);
        }
    }

    private static final String SCREEN_SHARING_PREFIX = "screen_sharing_";

    private String extractRealUserId(String userId) {
        if (userId != null && userId.startsWith(SCREEN_SHARING_PREFIX)) {
            return userId.substring(SCREEN_SHARING_PREFIX.length());
        }
        return userId;
    }

    private String getUserDisplayName(String userId, boolean screenSharing) {
        String realUserId = extractRealUserId(userId);
        UserCacheEntry entry = userDisplayNameCache.get(realUserId);
        if (entry != null && System.currentTimeMillis() < entry.expireTime) {
            return formatDisplayName(entry.displayName, screenSharing);
        }
        try {
            IMResult<InputOutputUserInfo> result = robotService.getUserInfo(realUserId);
            if (result != null && result.getErrorCode() == ErrorCode.ERROR_CODE_SUCCESS && result.getResult() != null) {
                String displayName = result.getResult().getDisplayName();
                if (displayName == null || displayName.isEmpty()) {
                    displayName = realUserId;
                }
                userDisplayNameCache.put(realUserId, new UserCacheEntry(displayName, System.currentTimeMillis() + USER_CACHE_EXPIRE_MS));
                return formatDisplayName(displayName, screenSharing);
            }
        } catch (Exception e) {
            LOG.error("Failed to get user info for userId={}", realUserId, e);
        }
        userDisplayNameCache.put(realUserId, new UserCacheEntry(realUserId, System.currentTimeMillis() + USER_CACHE_EXPIRE_MS));
        return formatDisplayName(realUserId, screenSharing);
    }

    private String formatDisplayName(String displayName, Boolean screenSharing) {
        if (screenSharing != null && screenSharing) {
            return displayName + "(屏幕共享)";
        }
        return displayName;
    }

    private String buildTranscript(List<TranscriptionRecord> records) {
        StringBuilder sb = new StringBuilder();
        for (TranscriptionRecord record : records) {
            String text = record.getCorrectedContent() != null ? record.getCorrectedContent() : record.getContent();
            sb.append("[").append(getUserDisplayName(record.getUserId(), record.getScreenSharing())).append("] ").append(text).append("\n");
        }
        return sb.toString();
    }

    private String buildOriginalText(List<TranscriptionRecord> records, int offset) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < records.size(); i++) {
            TranscriptionRecord record = records.get(i);
            String realUserId = extractRealUserId(record.getUserId());
            sb.append(i + 1 + offset).append(". [").append(realUserId).append("] ")
                    .append(record.getContent()).append("\n");
        }
        return sb.toString();
    }
}
