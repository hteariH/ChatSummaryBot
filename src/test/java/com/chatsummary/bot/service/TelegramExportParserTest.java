package com.chatsummary.bot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.Month;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TelegramExportParserTest {

    private TelegramExportParser parser;

    @BeforeEach
    void setUp() {
        parser = new TelegramExportParser();
    }

    @Test
    void parsesJsonMessagesRichTextMediaReactionsAndStats() {
        var json = """
                {
                  "name": "Dev Squad",
                  "type": "private_supergroup",
                  "id": 123456,
                  "messages": [
                    {
                      "id": 1,
                      "type": "service",
                      "date": "2026-01-01T00:00:00",
                      "actor": "Alice",
                      "action": "pin_message"
                    },
                    {
                      "id": 2,
                      "type": "message",
                      "date": "2025-12-31T23:59:00",
                      "from": "Alice",
                      "text": "Old year message"
                    },
                    {
                      "id": 3,
                      "type": "message",
                      "date": "2026-01-15T21:10:00",
                      "from": "Alice",
                      "text": "Happy New Year!",
                      "reactions": [{"emoji": "❤️", "count": 4}, {"emoji": "🔥", "count": 2}]
                    },
                    {
                      "id": 4,
                      "type": "message",
                      "date": "2026-01-15T21:15:00",
                      "from": "Bob",
                      "text": ["Check ", {"type": "link", "text": "https://example.com"}, " ", {"type": "bold", "text": "now"}],
                      "photo": "photos/photo_1.jpg"
                    },
                    {
                      "id": 5,
                      "type": "message",
                      "date": "2026-06-10T21:40:00",
                      "from": "Alice",
                      "media_type": "voice_message",
                      "text": ""
                    },
                    {
                      "id": 6,
                      "type": "message",
                      "date": "2026-06-10T22:00:00",
                      "from": "Charlie",
                      "media_type": "video_message",
                      "text": ""
                    },
                    {
                      "id": 7,
                      "type": "message",
                      "date": "2026-06-10T22:05:00",
                      "from": "Bob",
                      "sticker_emoji": "😂",
                      "text": ""
                    }
                  ]
                }
                """;

        var data = parser.parse(json.getBytes(StandardCharsets.UTF_8), "result.json", 2026);

        assertThat(data.chatName()).isEqualTo("Dev Squad");
        assertThat(data.year()).isEqualTo(2026);
        assertThat(data.totalMessages()).isEqualTo(5);
        assertThat(data.uniqueSenders()).isEqualTo(3);
        assertThat(data.messagesByMonth()).containsEntry(Month.JANUARY, 2).containsEntry(Month.JUNE, 3);
        assertThat(data.busiestDay()).isEqualTo(LocalDate.of(2026, 6, 10));
        assertThat(data.busiestDayCount()).isEqualTo(3);
        assertThat(data.peakHour()).isEqualTo(21);
        assertThat(data.peakHourCount()).isEqualTo(3);
        assertThat(data.photoCount()).isEqualTo(1);
        assertThat(data.voiceCount()).isEqualTo(1);
        assertThat(data.videoNoteCount()).isEqualTo(1);
        assertThat(data.stickerCount()).isEqualTo(1);
        assertThat(data.topSenders()).containsExactly(
                new TelegramExportParser.SenderCount("Alice", 2),
                new TelegramExportParser.SenderCount("Bob", 2),
                new TelegramExportParser.SenderCount("Charlie", 1));
        assertThat(data.textMessages()).hasSize(2);
        assertThat(data.textMessages().get(0).text()).isEqualTo("Happy New Year!");
        assertThat(data.textMessages().get(1).text()).isEqualTo("Check https://example.com now");
        assertThat(data.topReactedMessages()).hasSize(1);
        assertThat(data.topReactedMessages().get(0).reactionCount()).isEqualTo(6);
    }

    @Test
    void extractsResultJsonFromZipArchive() throws IOException {
        var json = """
                {
                  "name": "Zipped Chat",
                  "messages": [
                    {"id": 1, "type": "message", "date": "2026-03-01T10:00:00", "from": "Alice", "text": "From zip!"}
                  ]
                }
                """;
        var zipBytes = zip("ChatExport_2026/other.json", "{}", "ChatExport_2026/result.json", json);

        var data = parser.parse(zipBytes, "export.zip", 2026);

        assertThat(data.chatName()).isEqualTo("Zipped Chat");
        assertThat(data.totalMessages()).isEqualTo(1);
        assertThat(data.textMessages().get(0).text()).isEqualTo("From zip!");
    }

    @Test
    void defaultsToPreviousYearInEarlyJanuaryAndFallsBackToLatestYearInExport() {
        assertThat(TelegramExportParser.defaultTargetYear(LocalDate.of(2027, 1, 5))).isEqualTo(2026);
        assertThat(TelegramExportParser.defaultTargetYear(LocalDate.of(2026, 12, 31))).isEqualTo(2026);

        var export2024 = """
                {
                  "name": "Archive",
                  "messages": [
                    {"id": 1, "type": "message", "date": "2024-08-20T12:00:00", "from": "Alice", "text": "Summer 2024"}
                  ]
                }
                """;
        var auto = parser.parse(export2024.getBytes(StandardCharsets.UTF_8), "result.json", null,
                LocalDate.of(2026, 12, 31));
        assertThat(auto.year()).isEqualTo(2024);
        assertThat(auto.totalMessages()).isEqualTo(1);

        var explicit = parser.parse(export2024.getBytes(StandardCharsets.UTF_8), "result.json", 2026,
                LocalDate.of(2026, 12, 31));
        assertThat(explicit.year()).isEqualTo(2026);
        assertThat(explicit.totalMessages()).isZero();
    }

    @Test
    void rejectsNonExportJsonAndZipWithoutJson() throws IOException {
        assertThatThrownBy(() -> parser.parse("{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8),
                "result.json", 2026))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("messages");

        var zipWithoutJson = zip("readme.txt", "hello");
        assertThatThrownBy(() -> parser.parse(zipWithoutJson, "export.zip", 2026))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON");
    }

    private static byte[] zip(String... nameAndContent) throws IOException {
        var baos = new ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            for (int i = 0; i < nameAndContent.length; i += 2) {
                zos.putNextEntry(new ZipEntry(nameAndContent[i]));
                zos.write(nameAndContent[i + 1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
