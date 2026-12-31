package com.chatsummary.bot.service;

import com.chatsummary.bot.model.ChatMessage;
import com.chatsummary.bot.model.DailySummary;
import com.chatsummary.bot.service.TelegramExportParser.ExportMessage;
import com.chatsummary.bot.service.TelegramExportParser.ExportSummaryData;
import com.chatsummary.bot.util.TelegramLinks;
import com.google.genai.Client;
import com.google.genai.errors.ClientException;
import com.google.genai.errors.ServerException;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.Part;
import com.google.genai.types.ThinkingConfig;

import java.time.Month;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class GeminiSummaryService {

    private static final String EMPTY_DAILY_SUMMARY = "📭 No messages to summarize today.";
    private static final String EMPTY_MONTHLY_SUMMARY = "📭 No daily summaries found for this month.";
    private static final String EMPTY_YEARLY_SUMMARY = "📭 No messages found for this year.";

    /** Max transcript characters sent to Gemini in a single pass before switching to chunked map-reduce. */
    static final int MAX_YEAR_DIRECT_CHARS = 280_000;
    /** Max transcript characters per chunk during map-reduce summarization of large exports. */
    static final int MAX_YEAR_CHUNK_CHARS = 220_000;

    private static final DateTimeFormatter EXPORT_TIME_FORMATTER = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter EXPORT_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private static final int HTTP_TOO_MANY_REQUESTS = 429;
    private static final int HTTP_NOT_FOUND = 404;

    /**
     * Models tried in order. On a 429 (quota / rate limit exhausted) the request falls through to
     * the next model in the list; the first that responds wins.
     */
    private final List<String> models;
    /** Cap on output tokens per response; &lt;= 0 means "unset" (keep the model default). */
    private final int maxOutputTokens;
    /**
     * Thinking-token budget for "thinking" models. A negative value means "unset" (keep the model
     * default); {@code >= 0} caps internal reasoning so the model is forced to leave room for a
     * visible answer, preventing MAX_TOKENS empty responses on large multimodal transcripts
     * ({@code 0} disables thinking entirely).
     */
    private final int thinkingBudget;
    /**
     * When {@code true}, asks Gemini to return its reasoning as "thought" parts so the admin report
     * can include the thought process. Thought parts are excluded from {@code response.text()}, so
     * this never leaks into the summary sent to the chat — it only costs a few extra output tokens.
     */
    private final boolean includeThoughts;
    private final DateTimeFormatter timeFormatter = DateTimeFormatter.ofPattern("HH:mm")
            .withZone(ZoneId.systemDefault());
    private final Client client;
    private final VoiceStorageService voiceStorageService;
    private final AdminNotificationService adminNotificationService;

    public GeminiSummaryService(
            @Value("${gemini.api-key}") String apiKey,
            @Value("${gemini.models}") List<String> models,
            @Value("${gemini.max-output-tokens:-1}") int maxOutputTokens,
            @Value("${gemini.thinking-budget:-1}") int thinkingBudget,
            @Value("${gemini.include-thoughts:true}") boolean includeThoughts,
            VoiceStorageService voiceStorageService,
            AdminNotificationService adminNotificationService
    ) {
        this.models = models.stream()
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .toList();
        if (this.models.isEmpty()) {
            throw new IllegalStateException("gemini.models must list at least one model");
        }
        this.maxOutputTokens = maxOutputTokens;
        this.thinkingBudget = thinkingBudget;
        this.includeThoughts = includeThoughts;
        this.client = Client.builder()
                .apiKey(apiKey)
                .build();
        this.voiceStorageService = voiceStorageService;
        this.adminNotificationService = adminNotificationService;
    }

    /**
     * Builds the per-request generation config, or {@code null} when nothing is configured (so the
     * SDK sends no config, preserving model defaults).
     */
    private GenerateContentConfig buildConfig() {
        if (maxOutputTokens <= 0 && thinkingBudget < 0 && !includeThoughts) {
            return null;
        }
        var builder = GenerateContentConfig.builder();
        if (maxOutputTokens > 0) {
            builder.maxOutputTokens(maxOutputTokens);
        }
        if (thinkingBudget >= 0 || includeThoughts) {
            var thinking = ThinkingConfig.builder();
            if (thinkingBudget >= 0) {
                thinking.thinkingBudget(thinkingBudget);
            }
            if (includeThoughts) {
                thinking.includeThoughts(true);
            }
            builder.thinkingConfig(thinking.build());
        }
        return builder.build();
    }

    /**
     * Calls Gemini, walking the configured model list in order. It falls through to the next model
     * on HTTP 429 (rate limited / quota exhausted) or 404 (model unavailable / bad id) — both mean
     * "this model won't serve the request, try another". Any other {@link ClientException} (e.g.
     * 400/403) is rethrown immediately. A 5xx {@link ServerException} is logged and rethrown (not a
     * fallback trigger — it bubbles to the caller's {@code @Retryable} backoff). If every model is
     * skipped, the last such exception is rethrown (it is not retryable, so the caller does not keep
     * hammering an exhausted quota). Which fallback model ultimately answered is logged at INFO.
     */
    GenerateContentResponse generateContent(Content content) {
        var config = buildConfig();
        ClientException lastSkippable = null;
        for (int i = 0; i < models.size(); i++) {
            var current = models.get(i);
            try {
                var response = client.models.generateContent(current, content, config);
                if (i > 0) {
                    log.info("Gemini response produced by fallback model {}", current);
                }
                return response;
            } catch (ServerException e) {
                // 5xx is not a model-fallback trigger — it bubbles to @Retryable's backoff. Logged
                // here (instead of propagating silently) so the failing model and code are visible.
                log.warn("Gemini model {} returned a server error ({}), bubbling up to retry", current, e.code());
                throw e;
            } catch (ClientException e) {
                if (e.code() != HTTP_TOO_MANY_REQUESTS && e.code() != HTTP_NOT_FOUND) {
                    throw e;
                }
                lastSkippable = e;
                var reason = e.code() == HTTP_NOT_FOUND ? "404 (model unavailable)" : "429 (quota/rate limit)";
                if (i < models.size() - 1) {
                    log.warn("Gemini model {} returned {}, trying next model {}",
                            current, reason, models.get(i + 1));
                } else {
                    log.warn("Gemini model {} returned {} and no fallback models remain", current, reason);
                }
            }
        }
        throw lastSkippable;
    }

    /**
     * Extracts the response text, or classifies why it is empty. {@code MAX_TOKENS} means the model
     * ran out of output budget (usually on thinking) and produced no answer — deterministic for the
     * same input, so a {@link GeminiTruncatedResponseException} is thrown and <b>not</b> retried to
     * avoid burning quota. A prompt rejected by the content filter ({@code promptFeedback.blockReason},
     * no candidates at all) is equally deterministic and throws a non-retried
     * {@link GeminiBlockedResponseException}. Anything else empty is treated as a transient
     * {@link GeminiEmptyResponseException} and retried. The exception message carries the finish /
     * block reason so the admin failure alert shows <i>why</i> the response was empty.
     */
    static String requireText(GenerateContentResponse response, String operation) {
        var result = response.text();
        if (result != null && !result.isBlank()) {
            return result;
        }
        var finishReason = response.finishReason();
        var details = describeEmptyResponse(response);
        log.warn("Gemini returned no text for {} ({})", operation, details);
        var blockReason = response.promptFeedback().flatMap(feedback -> feedback.blockReason());
        if (blockReason.isPresent()) {
            throw new GeminiBlockedResponseException(
                    "Gemini blocked the prompt for " + operation + " (" + details + ")");
        }
        if (finishReason.knownEnum() == FinishReason.Known.MAX_TOKENS) {
            throw new GeminiTruncatedResponseException(
                    "Gemini hit MAX_TOKENS with no visible text for " + operation
                            + " — raise gemini.max-output-tokens or cap gemini.thinking-budget");
        }
        throw new GeminiEmptyResponseException(
                "Gemini returned empty response for " + operation + " (" + details + ")");
    }

    private static String describeEmptyResponse(GenerateContentResponse response) {
        var details = new ArrayList<String>();
        details.add("finishReason=" + response.finishReason());
        response.candidates().filter(list -> !list.isEmpty())
                .flatMap(list -> list.getFirst().finishMessage())
                .ifPresent(message -> details.add("finishMessage=" + message));
        response.candidates().ifPresentOrElse(
                list -> details.add("candidates=" + list.size()),
                () -> details.add("candidates=0"));
        response.promptFeedback().ifPresent(feedback -> {
            feedback.blockReason().ifPresent(reason -> details.add("blockReason=" + reason));
            feedback.blockReasonMessage().ifPresent(message -> details.add("blockReasonMessage=" + message));
        });
        response.modelVersion().ifPresent(model -> details.add("model=" + model));
        return String.join(", ", details);
    }

    @Retryable(
            retryFor = {ServerException.class, GeminiEmptyResponseException.class},
            maxAttemptsExpression = "${gemini.retry.max-attempts:5}",
            backoff = @Backoff(
                    delayExpression = "${gemini.retry.delay:10000}",
                    multiplierExpression = "${gemini.retry.multiplier:2}",
                    maxDelayExpression = "${gemini.retry.max-delay:60000}"
            )
    )
    public String summarize(List<ChatMessage> messages, String language, String customPrompt) {
        if (messages.isEmpty()) {
            return EMPTY_DAILY_SUMMARY;
        }

        var systemPrompt = """
                You are a helpful assistant that summarizes group chat conversations.
                Below is a transcript of group chat messages, where some messages might have attached images or voice messages immediately following their text.
                
                When answering prioritize language of the provided transcript, preferring %s over any other languages.

                Please provide a concise, well-structured summary that:
                1. Highlights the main topics discussed
                2. Notes any decisions made or action items
                3. Mentions key participants where relevant
                4. Uses bullet points for clarity
                5. Keeps it concise but informative
                6. If media is provided, transcribe/interpret the spoken audio in voice messages and round video notes, and incorporate the context of images, into the summary where relevant.
                7. Includes source links for the original messages in key points. Use only the source links provided in the transcript, use source links in format <a href="<source_link>">(link)</a>).
                
                Format the summary nicely for Telegram (use plain text with lots of emojis for readability and structure, you can use next HTML tags for formatting: <b>, <i>, <u>, <s>
                For every key point, add one or more relevant source URLs in parentheses at the end of the point.
                
                Negative prompt: markdown, code blocks, tables, lists, or any formatting that may not render well in Telegram.
                %s
                --- Chat Transcript Start ---
                """.formatted(
                language,
                customPrompt == null || customPrompt.isBlank() ? "" : "Additional instructions: " + customPrompt
        );

        var chatId = messages.getFirst().chatId();
        var parts = buildTranscriptParts(systemPrompt, messages, true);
        var response = generateContent(Content.builder().parts(parts).build());
        reportTokenUsage("summary", chatId, response);
        try {
            return requireText(response, "chat summary");
        } catch (GeminiBlockedResponseException blocked) {
            var textOnlyParts = buildTranscriptParts(systemPrompt, messages, false);
            if (textOnlyParts.size() == parts.size()) {
                // Nothing but text was sent, so dropping media cannot change the verdict.
                throw blocked;
            }
            // The content filter usually trips on an image / voice / video note. Re-ask with the
            // text transcript only, so the chat gets a summary instead of a skipped window.
            log.warn("Gemini blocked the multimodal prompt for chat {}, retrying text-only: {}",
                    chatId, blocked.getMessage());
            var textOnlyResponse = generateContent(Content.builder().parts(textOnlyParts).build());
            reportTokenUsage("summary (text-only fallback)", chatId, textOnlyResponse);
            return requireText(textOnlyResponse, "chat summary (text-only fallback)");
        }
    }

    /**
     * Builds the multimodal transcript: the system prompt, one text part per message, each
     * followed by its media. With {@code includeMedia == false} attachments are replaced by a
     * {@code [media omitted]} marker, so the result is pure text.
     */
    private List<Part> buildTranscriptParts(String systemPrompt, List<ChatMessage> messages, boolean includeMedia) {
        var parts = new ArrayList<Part>();
        parts.add(Part.fromText(systemPrompt));

        for (var message : messages) {
            var messageText = "[%s] %s | source: %s | %s: %s".formatted(
                    timeFormatter.format(message.timestamp()),
                    messageReference(message),
                    messageSource(message),
                    message.senderName(),
                    message.text()
            );
            if (!includeMedia && !message.attachments().isEmpty()) {
                messageText += " [media omitted]";
            }
            parts.add(Part.fromText(messageText));
            if (!includeMedia) {
                continue;
            }

            for (var attachment : message.attachments()) {
                if (attachment.data() != null) {
                    parts.add(Part.fromBytes(attachment.data().getData(), attachment.contentType()));
                } else if (attachment.filePath() != null) {
                    byte[] voiceData = voiceStorageService.loadVoice(attachment.filePath());
                    if (voiceData != null) {
                        parts.add(Part.fromBytes(voiceData, attachment.contentType()));
                    }
                }
            }
        }

        parts.add(Part.fromText("--- End of Transcript ---"));
        return parts;
    }

    private void reportTokenUsage(String operation, long chatId, GenerateContentResponse response) {
        var thoughts = extractThoughts(response);
        response.usageMetadata().ifPresent(usage -> adminNotificationService.notifyTokenUsage(
                operation,
                chatId,
                usage.promptTokenCount().orElse(0),
                usage.thoughtsTokenCount().orElse(0),
                usage.candidatesTokenCount().orElse(0),
                usage.totalTokenCount().orElse(0),
                thoughts
        ));
    }

    /**
     * Concatenates the model's "thought" parts (returned only when {@code includeThoughts} is on),
     * or {@code null} when the response carries none. Reporting must never break summarization, so
     * any extraction failure — including the finish-reason check inside {@link
     * GenerateContentResponse#parts()} — is swallowed and left to {@link #requireText} to classify.
     */
    private String extractThoughts(GenerateContentResponse response) {
        try {
            var parts = response.parts();
            if (parts == null) {
                return null;
            }
            var thoughts = parts.stream()
                    .filter(part -> part.thought().orElse(false))
                    .map(part -> part.text().orElse(""))
                    .filter(text -> !text.isBlank())
                    .collect(java.util.stream.Collectors.joining("\n\n"));
            return thoughts.isBlank() ? null : thoughts;
        } catch (RuntimeException exception) {
            log.debug("Could not extract thought parts from Gemini response", exception);
            return null;
        }
    }

    private static String messageReference(ChatMessage message) {
        if (message.telegramMessageId() == null) {
            return "message id unavailable";
        }

        return "message #" + message.telegramMessageId();
    }

    private static String messageSource(ChatMessage message) {
        if (message.telegramMessageId() == null) {
            return "source link unavailable";
        }

        return TelegramLinks.messageUrl(message.chatId(), message.telegramMessageId())
                .orElseGet(() -> messageReference(message));
    }

    @Retryable(
            retryFor = {ServerException.class, GeminiEmptyResponseException.class},
            maxAttemptsExpression = "${gemini.retry.max-attempts:5}",
            backoff = @Backoff(
                    delayExpression = "${gemini.retry.delay:10000}",
                    multiplierExpression = "${gemini.retry.multiplier:2}",
                    maxDelayExpression = "${gemini.retry.max-delay:60000}"
            )
    )
    public String summarizeMonthly(List<DailySummary> summaries, String language) {
        if (summaries.isEmpty()) {
            return EMPTY_MONTHLY_SUMMARY;
        }

        var allSummariesText = summaries.stream()
                .map(summary -> """
                        --- Daily Summary [%s] ---
                        %s""".formatted(timeFormatter.format(summary.timestamp()), summary.text()))
                .collect(java.util.stream.Collectors.joining("\n\n"));

        var prompt = """
                You are a helpful assistant that creates a monthly digest from daily chat summaries.
                Below are the daily summaries for the past month.
                
                When answering prioritize language of the provided summaries, preferring %s over any other languages.
                
                Please provide a comprehensive monthly report that:
                1. Highlights the most significant events and topics of the month
                2. Tracks the progress of ongoing discussions or projects
                3. Summarizes key outcomes and decisions
                4. Is well-structured with clear sections
                5. Includes source links for key points. Use only the source links already present in the daily summaries below, and keep them in the format <a href="<source_link>">(link)</a>.

                Format the report nicely for Telegram (use plain text with lots of emojis for readability and structure, you can use next HTML tags for formatting: <b>, <i>, <u>, <s>, <a>).
                For every key point, add one or more relevant source URLs in parentheses at the end of the point.

                Negative prompt: markdown, code blocks, tables, lists, or any formatting that may not render well in Telegram.

                --- Monthly Data ---
                %s
                --- End of Data ---
                """.formatted(language, allSummariesText);

        var content = Content.builder()
                .parts(List.of(Part.fromText(prompt)))
                .build();

        var response = generateContent(content);
        reportTokenUsage("monthly summary", summaries.getFirst().chatId(), response);
        return requireText(response, "monthly summary");
    }

    @Retryable(
            retryFor = {ServerException.class, GeminiEmptyResponseException.class},
            maxAttemptsExpression = "${gemini.retry.max-attempts:5}",
            backoff = @Backoff(
                    delayExpression = "${gemini.retry.delay:10000}",
                    multiplierExpression = "${gemini.retry.multiplier:2}",
                    maxDelayExpression = "${gemini.retry.max-delay:60000}"
            )
    )
    public String summarizeYearExport(long chatId, ExportSummaryData data, String language) {
        if (data == null || data.totalMessages() == 0) {
            return EMPTY_YEARLY_SUMMARY;
        }

        var statsBlock = formatYearStats(data);
        var formattedTranscript = formatExportMessages(data.textMessages());

        if (formattedTranscript.length() <= MAX_YEAR_DIRECT_CHARS) {
            var prompt = buildFinalYearPrompt(data.year(), language, statsBlock,
                    "--- Full Year Chat Transcript ---\n"
                            + (formattedTranscript.isEmpty() ? "(no text messages — media/stickers only)" : formattedTranscript)
                            + "\n--- End of Transcript ---");
            var response = generateContent(Content.builder().parts(List.of(Part.fromText(prompt))).build());
            reportTokenUsage("yearly export summary", chatId, response);
            return requireText(response, "yearly export summary");
        }

        var chunks = buildYearChunks(data.year(), data.textMessages(), MAX_YEAR_CHUNK_CHARS);
        log.info("Year export for chat {} ({} chars) split into {} period chunks for map-reduce",
                chatId, formattedTranscript.length(), chunks.size());

        var periodDigests = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            var chunkPrompt = buildPeriodChunkPrompt(data.year(), chunk.label(), language, chunk.transcript());
            var chunkResponse = generateContent(Content.builder().parts(List.of(Part.fromText(chunkPrompt))).build());
            reportTokenUsage("yearly export chunk %d/%d (%s)".formatted(i + 1, chunks.size(), chunk.label()),
                    chatId, chunkResponse);
            var digest = requireText(chunkResponse, "yearly export chunk " + chunk.label());
            periodDigests.append("--- Period Digest [").append(chunk.label()).append("] ---\n")
                    .append(digest).append("\n\n");
        }

        var finalPrompt = buildFinalYearPrompt(data.year(), language, statsBlock,
                "--- Period Digests Across the Year ---\n" + periodDigests + "--- End of Period Digests ---");
        var finalResponse = generateContent(Content.builder().parts(List.of(Part.fromText(finalPrompt))).build());
        reportTokenUsage("yearly export summary (final)", chatId, finalResponse);
        return requireText(finalResponse, "yearly export summary (final)");
    }

    static String formatYearStats(ExportSummaryData data) {
        var sb = new StringBuilder();
        sb.append("=== Verified Year Statistics (").append(data.year()).append(") ===\n");
        if (data.chatName() != null && !data.chatName().isBlank()) {
            sb.append("Chat: ").append(data.chatName()).append('\n');
        }
        sb.append("Total messages: ").append(data.totalMessages()).append('\n');
        sb.append("Unique active participants: ").append(data.uniqueSenders()).append('\n');

        if (!data.messagesByMonth().isEmpty()) {
            var byMonth = new ArrayList<String>();
            for (var month : Month.values()) {
                var count = data.messagesByMonth().get(month);
                if (count != null && count > 0) {
                    var monthLabel = month.name().substring(0, 1)
                            + month.name().substring(1, 3).toLowerCase(Locale.ROOT);
                    byMonth.add(monthLabel + ": " + count);
                }
            }
            sb.append("Messages by month: ").append(String.join(", ", byMonth)).append('\n');
        }

        if (data.busiestDay() != null) {
            sb.append("Busiest day: ").append(EXPORT_DATE_FORMATTER.format(data.busiestDay()))
                    .append(" (").append(data.busiestDayCount()).append(" messages)\n");
        }
        if (data.peakHourCount() > 0) {
            sb.append("Peak activity hour: %02d:00 (%d messages)\n".formatted(data.peakHour(), data.peakHourCount()));
        }
        sb.append("Media breakdown: ")
                .append(data.photoCount()).append(" photos, ")
                .append(data.voiceCount()).append(" voice messages, ")
                .append(data.videoNoteCount()).append(" video notes, ")
                .append(data.stickerCount()).append(" stickers\n");

        if (!data.topSenders().isEmpty()) {
            sb.append("Top participants by message count:\n");
            for (int i = 0; i < data.topSenders().size(); i++) {
                var sender = data.topSenders().get(i);
                sb.append(i + 1).append(". ").append(sender.name()).append(" — ")
                        .append(sender.count()).append(" messages\n");
            }
        }

        if (!data.topReactedMessages().isEmpty()) {
            sb.append("Most reacted messages of the year:\n");
            for (var msg : data.topReactedMessages()) {
                sb.append("- [").append(EXPORT_DATE_FORMATTER.format(msg.dateTime())).append("] ")
                        .append(msg.sender()).append(" (").append(msg.reactionCount()).append(" reactions): ")
                        .append(msg.text()).append('\n');
            }
        }
        return sb.toString();
    }

    static String formatExportMessages(List<ExportMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        var sb = new StringBuilder();
        for (var msg : messages) {
            sb.append('[').append(EXPORT_TIME_FORMATTER.format(msg.dateTime())).append("] ")
                    .append(msg.sender()).append(": ").append(msg.text()).append('\n');
        }
        return sb.toString();
    }

    /**
     * Groups messages by month, evenly samples any single month that exceeds {@code maxChunkChars}
     * (keeping reacted messages), and packs adjacent months into chunks up to {@code maxChunkChars}
     * so we minimize Gemini calls while covering the entire year.
     */
    static List<YearPeriodChunk> buildYearChunks(int year, List<ExportMessage> messages, int maxChunkChars) {
        var byMonth = new EnumMap<Month, List<ExportMessage>>(Month.class);
        for (var msg : messages) {
            byMonth.computeIfAbsent(msg.dateTime().getMonth(), ignored -> new ArrayList<>()).add(msg);
        }

        var chunks = new ArrayList<YearPeriodChunk>();
        var currentText = new StringBuilder();
        Month startMonth = null;
        Month endMonth = null;

        for (var month : Month.values()) {
            var monthMessages = byMonth.get(month);
            if (monthMessages == null || monthMessages.isEmpty()) {
                continue;
            }
            var monthText = formatMonthBounded(monthMessages, maxChunkChars);
            if (currentText.length() > 0 && currentText.length() + monthText.length() > maxChunkChars) {
                chunks.add(new YearPeriodChunk(formatPeriodLabel(year, startMonth, endMonth), currentText.toString()));
                currentText.setLength(0);
                startMonth = null;
            }
            if (startMonth == null) {
                startMonth = month;
            }
            endMonth = month;
            currentText.append(monthText);
        }

        if (currentText.length() > 0 && startMonth != null) {
            chunks.add(new YearPeriodChunk(formatPeriodLabel(year, startMonth, endMonth), currentText.toString()));
        }
        return chunks;
    }

    private static String formatMonthBounded(List<ExportMessage> monthMessages, int maxChars) {
        var full = formatExportMessages(monthMessages);
        if (full.length() <= maxChars) {
            return full;
        }

        // Always keep the most-reacted messages of the month, then evenly sample the rest.
        var prioritized = new LinkedHashSet<ExportMessage>();
        monthMessages.stream()
                .filter(msg -> msg.reactionCount() > 0)
                .sorted(Comparator.comparingInt(ExportMessage::reactionCount).reversed())
                .limit(25)
                .forEach(prioritized::add);

        double ratio = (double) maxChars / full.length();
        int targetCount = Math.max(1, (int) Math.floor(monthMessages.size() * ratio * 0.9));
        double step = (double) monthMessages.size() / targetCount;
        for (int i = 0; i < targetCount; i++) {
            int idx = Math.min(monthMessages.size() - 1, (int) Math.floor(i * step));
            prioritized.add(monthMessages.get(idx));
        }

        var selected = new ArrayList<>(prioritized);
        selected.sort(Comparator.comparing(ExportMessage::dateTime));

        var sb = new StringBuilder();
        for (var msg : selected) {
            var line = "[" + EXPORT_TIME_FORMATTER.format(msg.dateTime()) + "] "
                    + msg.sender() + ": " + msg.text() + '\n';
            if (sb.length() + line.length() > maxChars) {
                break;
            }
            sb.append(line);
        }
        return sb.toString();
    }

    private static String formatPeriodLabel(int year, Month start, Month end) {
        if (start == end) {
            return "%d-%02d".formatted(year, start.getValue());
        }
        return "%d-%02d..%02d".formatted(year, start.getValue(), end.getValue());
    }

    private static String buildPeriodChunkPrompt(int year, String periodLabel, String language, String transcript) {
        return """
                You are extracting highlights from a group chat export for period %s (part of %d Year in Review).
                Write your notes in the primary language of the chat transcript, preferring %s when ambiguous.

                Extract concisely:
                1. Major events, milestones, trips, launches, or big news discussed in this period (with approximate dates)
                2. Memorable moments, funny episodes, inside jokes, or standout quotes (attributed to exact participant names)
                3. Ongoing themes, hobbies, projects, or debates
                4. Notable participant contributions

                Keep it factual and grounded strictly in the transcript (do not invent anything). Plain text with concise bullets.

                --- Transcript (%s) ---
                %s
                --- End of Transcript ---
                """.formatted(periodLabel, year, language, periodLabel, transcript);
    }

    private static String buildFinalYearPrompt(int year, String language, String statsBlock, String contentBlock) {
        return """
                You are creating a warm, entertaining, celebratory "%d Year in Review" digest for a Telegram group chat!
                Write the entire Year in Review in the primary language of the chat content below, preferring %s when ambiguous.

                Create a memorable, well-structured Year in Review that includes:
                1. A festive opening capturing the vibe of the chat in %d
                2. Key numbers & highlights from the year — use ONLY the exact verified statistics provided below (never invent or alter numbers)
                3. Main events, milestones, and unforgettable moments of %d (chronologically or grouped by theme, referencing months/dates where helpful)
                4. Recurring topics, ongoing projects, inside jokes, and standout quotes/most-reacted moments
                5. Fun, friendly "Awards / Nominations of %d" for notable participants — strictly grounded in what they actually said or did in the chat
                6. A warm closing toast and wishes for %d

                Formatting rules for Telegram HTML:
                - Use emojis generously for section headers, awards, and readability.
                - Allowed HTML tags ONLY: <b>, <i>, <u>, <s>, <a>.
                - Keep HTML tags properly closed on the same line so message splitting never breaks markup.
                - Keep it engaging and punchy (around 2500-3800 characters so it reads nicely in Telegram).

                Negative prompt: NO markdown (no **, *, #, ```, or - markdown tables), NO <br> or <p> tags, NO fabricated events or statistics.

                %s
                %s
                """.formatted(year, language, year, year, year, year + 1, statsBlock, contentBlock);
    }

    record YearPeriodChunk(String label, String transcript) {
    }

}
