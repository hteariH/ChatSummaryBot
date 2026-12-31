package com.chatsummary.bot.service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.stereotype.Service;

/**
 * Streaming parser for Telegram Desktop JSON exports ({@code result.json}, optionally wrapped in a
 * {@code .zip} archive). Computes exact year-level statistics across every message while keeping
 * only compact text lines for Gemini summarization.
 */
@Service
public class TelegramExportParser {

    /** Safety cap on decompressed JSON size when reading from a ZIP archive (150 MB). */
    static final int MAX_UNCOMPRESSED_BYTES = 150 * 1024 * 1024;
    /** Maximum characters retained per individual message in the transcript fed to Gemini. */
    static final int MAX_MESSAGE_TEXT_CHARS = 500;
    /** Maximum top senders kept in verified statistics. */
    private static final int TOP_SENDERS_LIMIT = 10;
    /** Maximum top reacted messages kept in verified statistics. */
    private static final int TOP_REACTED_LIMIT = 15;

    private final JsonFactory jsonFactory = new JsonFactory();

    /**
     * Parses a Telegram Desktop export ({@code .json} or {@code .zip}) for the given year.
     *
     * <p>When {@code requestedYear} is {@code null}, defaults to the current year (or the previous
     * year during Jan 1–15), and if the export has no messages in that default year, automatically
     * falls back to the latest year present in the file.
     */
    public ExportSummaryData parse(byte[] rawBytes, String fileName, Integer requestedYear) {
        return parse(rawBytes, fileName, requestedYear, LocalDate.now());
    }

    ExportSummaryData parse(byte[] rawBytes, String fileName, Integer requestedYear, LocalDate today) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new IllegalArgumentException("Export file is empty");
        }

        byte[] jsonBytes = extractJsonBytes(rawBytes, fileName);
        int targetYear = requestedYear != null ? requestedYear : defaultTargetYear(today);

        var pass = parseJsonForYear(jsonBytes, targetYear);
        if (pass.data().totalMessages() == 0 && requestedYear == null && pass.latestYear() != null
                && pass.latestYear() != targetYear) {
            pass = parseJsonForYear(jsonBytes, pass.latestYear());
        }
        return pass.data();
    }

    static int defaultTargetYear(LocalDate today) {
        if (today.getMonth() == Month.JANUARY && today.getDayOfMonth() <= 15) {
            return today.getYear() - 1;
        }
        return today.getYear();
    }

    static boolean isSupportedFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return false;
        }
        var lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".json") || lower.endsWith(".zip");
    }

    private byte[] extractJsonBytes(byte[] rawBytes, String fileName) {
        boolean isZip = isZipArchive(rawBytes, fileName);
        if (!isZip) {
            return rawBytes;
        }

        byte[] fallbackJson = null;
        try (var zis = new ZipInputStream(new ByteArrayInputStream(rawBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                var entryName = entry.getName().toLowerCase(Locale.ROOT);
                if (!entryName.endsWith(".json")) {
                    continue;
                }
                boolean isResultJson = entryName.equals("result.json") || entryName.endsWith("/result.json");
                if (isResultJson) {
                    return readBounded(zis, MAX_UNCOMPRESSED_BYTES);
                }
                if (fallbackJson == null) {
                    fallbackJson = readBounded(zis, MAX_UNCOMPRESSED_BYTES);
                }
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("Failed to read ZIP archive", exception);
        }

        if (fallbackJson != null) {
            return fallbackJson;
        }
        throw new IllegalArgumentException("ZIP archive does not contain a JSON export file");
    }

    private static boolean isZipArchive(byte[] rawBytes, String fileName) {
        if (rawBytes.length >= 4
                && rawBytes[0] == 'P' && rawBytes[1] == 'K' && rawBytes[2] == 3 && rawBytes[3] == 4) {
            return true;
        }
        return fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    private static byte[] readBounded(InputStream input, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream();
        var buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IllegalArgumentException(
                        "Decompressed JSON exceeds maximum supported size (" + (maxBytes / (1024 * 1024)) + " MB)");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private ParsePass parseJsonForYear(byte[] jsonBytes, int targetYear) {
        String chatName = null;
        boolean foundMessagesArray = false;
        Integer latestYear = null;

        int totalMessages = 0;
        int photoCount = 0;
        int voiceCount = 0;
        int videoNoteCount = 0;
        int stickerCount = 0;

        var messagesByMonth = new EnumMap<Month, Integer>(Month.class);
        var senderCounts = new HashMap<String, Integer>();
        var dayCounts = new HashMap<LocalDate, Integer>();
        var hourCounts = new int[24];
        var textMessages = new ArrayList<ExportMessage>();
        var reactedMessages = new ArrayList<ExportMessage>();

        try (var parser = jsonFactory.createParser(jsonBytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException("Expected top-level JSON object in Telegram export");
            }

            while (parser.nextToken() != JsonToken.END_OBJECT) {
                var fieldName = parser.currentName();
                var valueToken = parser.nextToken();

                if ("name".equals(fieldName) && valueToken == JsonToken.VALUE_STRING) {
                    chatName = parser.getText();
                } else if ("messages".equals(fieldName) && valueToken == JsonToken.START_ARRAY) {
                    foundMessagesArray = true;
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        if (parser.currentToken() != JsonToken.START_OBJECT) {
                            parser.skipChildren();
                            continue;
                        }
                        var raw = readMessageObject(parser);
                        if (!"message".equals(raw.type) || raw.dateTime == null) {
                            continue;
                        }

                        int msgYear = raw.dateTime.getYear();
                        if (latestYear == null || msgYear > latestYear) {
                            latestYear = msgYear;
                        }
                        if (msgYear != targetYear) {
                            continue;
                        }

                        totalMessages++;
                        var sender = (raw.sender == null || raw.sender.isBlank()) ? "Unknown" : raw.sender.trim();
                        senderCounts.merge(sender, 1, Integer::sum);
                        messagesByMonth.merge(raw.dateTime.getMonth(), 1, Integer::sum);
                        dayCounts.merge(raw.dateTime.toLocalDate(), 1, Integer::sum);
                        hourCounts[raw.dateTime.getHour()]++;

                        if (raw.hasPhoto) {
                            photoCount++;
                        }
                        if ("voice_message".equals(raw.mediaType)) {
                            voiceCount++;
                        } else if ("video_message".equals(raw.mediaType)) {
                            videoNoteCount++;
                        } else if ("sticker".equals(raw.mediaType) || raw.hasStickerEmoji) {
                            stickerCount++;
                        }

                        var normalizedText = normalizeText(raw.text);
                        if (!normalizedText.isEmpty()) {
                            var entry = new ExportMessage(raw.dateTime, sender, normalizedText, raw.reactionCount);
                            textMessages.add(entry);
                            if (raw.reactionCount > 0) {
                                reactedMessages.add(entry);
                            }
                        }
                    }
                } else {
                    parser.skipChildren();
                }
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("Failed to parse Telegram JSON export", exception);
        }

        if (!foundMessagesArray) {
            throw new IllegalArgumentException("JSON file does not look like a Telegram export (missing 'messages')");
        }

        textMessages.sort(Comparator.comparing(ExportMessage::dateTime));

        var topSenders = senderCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(TOP_SENDERS_LIMIT)
                .map(entry -> new SenderCount(entry.getKey(), entry.getValue()))
                .toList();

        var busiestDayEntry = dayCounts.entrySet().stream()
                .max(Map.Entry.<LocalDate, Integer>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey()))
                .orElse(null);

        int peakHour = 0;
        int peakHourCount = 0;
        for (int hour = 0; hour < 24; hour++) {
            if (hourCounts[hour] > peakHourCount) {
                peakHourCount = hourCounts[hour];
                peakHour = hour;
            }
        }

        var topReacted = reactedMessages.stream()
                .sorted(Comparator.comparingInt(ExportMessage::reactionCount).reversed()
                        .thenComparing(ExportMessage::dateTime))
                .limit(TOP_REACTED_LIMIT)
                .toList();

        var data = new ExportSummaryData(
                chatName,
                targetYear,
                totalMessages,
                senderCounts.size(),
                Map.copyOf(messagesByMonth),
                topSenders,
                busiestDayEntry == null ? null : busiestDayEntry.getKey(),
                busiestDayEntry == null ? 0 : busiestDayEntry.getValue(),
                peakHour,
                peakHourCount,
                photoCount,
                voiceCount,
                videoNoteCount,
                stickerCount,
                List.copyOf(textMessages),
                topReacted
        );
        return new ParsePass(data, latestYear);
    }

    private RawMessage readMessageObject(JsonParser parser) throws IOException {
        var raw = new RawMessage();
        String dateIso = null;
        String dateUnix = null;

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            var field = parser.currentName();
            var token = parser.nextToken();
            switch (field) {
                case "type" -> {
                    if (token == JsonToken.VALUE_STRING) {
                        raw.type = parser.getText();
                    } else {
                        parser.skipChildren();
                    }
                }
                case "date" -> {
                    if (token == JsonToken.VALUE_STRING) {
                        dateIso = parser.getText();
                    } else {
                        parser.skipChildren();
                    }
                }
                case "date_unixtime" -> {
                    if (token == JsonToken.VALUE_STRING || token == JsonToken.VALUE_NUMBER_INT) {
                        dateUnix = parser.getText();
                    } else {
                        parser.skipChildren();
                    }
                }
                case "from" -> {
                    if (token == JsonToken.VALUE_STRING) {
                        raw.sender = parser.getText();
                    } else {
                        parser.skipChildren();
                    }
                }
                case "photo" -> {
                    raw.hasPhoto = token != JsonToken.VALUE_NULL;
                    parser.skipChildren();
                }
                case "media_type" -> {
                    if (token == JsonToken.VALUE_STRING) {
                        raw.mediaType = parser.getText();
                    } else {
                        parser.skipChildren();
                    }
                }
                case "sticker_emoji" -> {
                    raw.hasStickerEmoji = token == JsonToken.VALUE_STRING && !parser.getText().isBlank();
                    parser.skipChildren();
                }
                case "text" -> raw.text = readTextField(parser, token);
                case "reactions" -> raw.reactionCount = readReactionCount(parser, token);
                default -> parser.skipChildren();
            }
        }

        raw.dateTime = parseDateTime(dateIso, dateUnix);
        return raw;
    }

    private String readTextField(JsonParser parser, JsonToken token) throws IOException {
        if (token == JsonToken.VALUE_STRING) {
            return parser.getText();
        }
        if (token != JsonToken.START_ARRAY) {
            parser.skipChildren();
            return "";
        }

        var builder = new StringBuilder();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            var itemToken = parser.currentToken();
            if (itemToken == JsonToken.VALUE_STRING) {
                builder.append(parser.getText());
            } else if (itemToken == JsonToken.START_OBJECT) {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    var subField = parser.currentName();
                    var subToken = parser.nextToken();
                    if ("text".equals(subField) && subToken == JsonToken.VALUE_STRING) {
                        builder.append(parser.getText());
                    } else {
                        parser.skipChildren();
                    }
                }
            } else {
                parser.skipChildren();
            }
        }
        return builder.toString();
    }

    private int readReactionCount(JsonParser parser, JsonToken token) throws IOException {
        if (token != JsonToken.START_ARRAY) {
            parser.skipChildren();
            return 0;
        }
        int sum = 0;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.START_OBJECT) {
                parser.skipChildren();
                continue;
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                var subField = parser.currentName();
                var subToken = parser.nextToken();
                if ("count".equals(subField) && subToken == JsonToken.VALUE_NUMBER_INT) {
                    sum += parser.getIntValue();
                } else {
                    parser.skipChildren();
                }
            }
        }
        return sum;
    }

    private static LocalDateTime parseDateTime(String dateIso, String dateUnix) {
        if (dateIso != null && !dateIso.isBlank()) {
            try {
                return LocalDateTime.parse(dateIso.trim());
            } catch (DateTimeParseException ignored) {
                // Fall back to date_unixtime below.
            }
        }
        if (dateUnix != null && !dateUnix.isBlank()) {
            try {
                long epochSeconds = Long.parseLong(dateUnix.trim());
                return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneId.systemDefault());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String normalizeText(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        var collapsed = text.replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= MAX_MESSAGE_TEXT_CHARS) {
            return collapsed;
        }
        return collapsed.substring(0, MAX_MESSAGE_TEXT_CHARS).trim() + "…";
    }

    private record ParsePass(ExportSummaryData data, Integer latestYear) {
    }

    private static final class RawMessage {
        String type;
        LocalDateTime dateTime;
        String sender;
        String text;
        boolean hasPhoto;
        String mediaType;
        boolean hasStickerEmoji;
        int reactionCount;
    }

    public record SenderCount(String name, int count) {
    }

    public record ExportMessage(LocalDateTime dateTime, String sender, String text, int reactionCount) {
    }

    public record ExportSummaryData(
            String chatName,
            int year,
            int totalMessages,
            int uniqueSenders,
            Map<Month, Integer> messagesByMonth,
            List<SenderCount> topSenders,
            LocalDate busiestDay,
            int busiestDayCount,
            int peakHour,
            int peakHourCount,
            int photoCount,
            int voiceCount,
            int videoNoteCount,
            int stickerCount,
            List<ExportMessage> textMessages,
            List<ExportMessage> topReactedMessages
    ) {
    }
}
