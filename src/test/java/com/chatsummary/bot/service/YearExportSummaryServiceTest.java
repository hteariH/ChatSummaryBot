package com.chatsummary.bot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.chatsummary.bot.model.ChatConfig;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class YearExportSummaryServiceTest {

    private static final long CHAT_ID = -100123456L;

    private TelegramDownloadService downloadService;
    private TelegramExportParser parser;
    private GeminiSummaryService geminiSummaryService;
    private ChatConfigService chatConfigService;
    private YearExportSummaryService service;

    @BeforeEach
    void setUp() {
        downloadService = mock(TelegramDownloadService.class);
        parser = new TelegramExportParser();
        geminiSummaryService = mock(GeminiSummaryService.class);
        chatConfigService = mock(ChatConfigService.class);
        service = new YearExportSummaryService(downloadService, parser, geminiSummaryService, chatConfigService);

        var config = new ChatConfig(CHAT_ID, 21);
        config.setLanguage("Russian");
        when(chatConfigService.getChatConfig(CHAT_ID)).thenReturn(config);
    }

    @Test
    void parsesOptionalYearArgument() {
        assertThat(service.parseYearArgument("/yearsummary")).isNull();
        assertThat(service.parseYearArgument("/yearsummary@mybot")).isNull();
        assertThat(service.parseYearArgument("/yearsummary 2026")).isEqualTo(2026);
        assertThat(service.parseYearArgument("/yearly@mybot   2025 ")).isEqualTo(2025);

        assertThatThrownBy(() -> service.parseYearArgument("/yearsummary abc"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.parseYearArgument("/yearsummary 1995"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesUnsupportedExtensionAndFileSize() {
        assertThat(service.validateDocument(CHAT_ID, "history.html", 1024L))
                .contains("result.json");
        assertThat(service.validateDocument(CHAT_ID, "result.json",
                YearExportSummaryService.TELEGRAM_MAX_FILE_BYTES + 1))
                .contains("20 МБ");
        assertThat(service.validateDocument(CHAT_ID, "result.json", 5000L)).isNull();
        assertThat(service.validateDocument(CHAT_ID, "ChatExport.ZIP", 5000L)).isNull();
    }

    @Test
    void generatesLocalizedYearSummaryFromExport() {
        var json = """
                {
                  "name": "Friends",
                  "messages": [
                    {"id": 1, "type": "message", "date": "2026-04-01T12:00:00", "from": "Анна", "text": "Привет!"}
                  ]
                }
                """;
        when(downloadService.downloadBytes("file-1")).thenReturn(json.getBytes(StandardCharsets.UTF_8));
        when(geminiSummaryService.summarizeYearExport(eq(CHAT_ID), any(), eq("Russian")))
                .thenReturn("Отличный был год!");

        var result = service.generateFromExport(CHAT_ID, "file-1", "result.json", 123L, 2026);

        assertThat(result).isEqualTo("🎆 <b>Итоги 2026 года</b>\n\nОтличный был год!");
    }

    @Test
    void returnsLocalizedEmptyNoticeWhenExportHasNoMessagesForRequestedYear() {
        var json = """
                {
                  "name": "Friends",
                  "messages": [
                    {"id": 1, "type": "message", "date": "2024-04-01T12:00:00", "from": "Анна", "text": "Старое"}
                  ]
                }
                """;
        when(downloadService.downloadBytes("file-2")).thenReturn(json.getBytes(StandardCharsets.UTF_8));

        var result = service.generateFromExport(CHAT_ID, "file-2", "result.json", 123L, 2026);

        assertThat(result).contains("2026");
        verify(geminiSummaryService, never()).summarizeYearExport(eq(CHAT_ID), any(), any());
    }
}
