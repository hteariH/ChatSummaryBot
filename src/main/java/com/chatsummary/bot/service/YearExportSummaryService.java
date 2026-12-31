package com.chatsummary.bot.service;

import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Generates a Year in Review digest from a user-supplied Telegram Desktop chat export
 * ({@code result.json} or a {@code .zip} containing it).
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class YearExportSummaryService {

    /** Telegram Bot API getFile limit (20 MB). */
    public static final long TELEGRAM_MAX_FILE_BYTES = 20L * 1024L * 1024L;
    private static final int MIN_SUPPORTED_YEAR = 2000;
    private static final int MAX_SUPPORTED_YEAR = 2100;

    private final TelegramDownloadService telegramDownloadService;
    private final TelegramExportParser telegramExportParser;
    private final GeminiSummaryService geminiSummaryService;
    private final ChatConfigService chatConfigService;

    /**
     * Parses an optional year argument from a command like {@code /yearsummary 2026}.
     * Returns {@code null} when no argument was given, or throws {@link IllegalArgumentException}
     * if the argument is not a valid 4-digit year.
     */
    public Integer parseYearArgument(String commandText) {
        if (commandText == null) {
            return null;
        }
        var parts = commandText.trim().split("\\s+", 2);
        if (parts.length < 2 || parts[1].isBlank()) {
            return null;
        }
        var rawYear = parts[1].trim();
        try {
            int year = Integer.parseInt(rawYear);
            if (year < MIN_SUPPORTED_YEAR || year > MAX_SUPPORTED_YEAR) {
                throw new IllegalArgumentException("Year out of range: " + year);
            }
            return year;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Invalid year: " + rawYear, exception);
        }
    }

    /**
     * Validates document metadata before downloading; returns a localized error message if invalid,
     * or {@code null} when the file is eligible for processing.
     */
    public String validateDocument(long chatId, String fileName, Long fileSize) {
        if (!TelegramExportParser.isSupportedFileName(fileName)) {
            return unsupportedFileMessage(chatId);
        }
        if (fileSize != null && fileSize > TELEGRAM_MAX_FILE_BYTES) {
            return fileTooLargeMessage(chatId);
        }
        return null;
    }

    /**
     * Downloads, parses, and summarizes the exported chat history for the requested (or default)
     * year, returning a Telegram-HTML formatted message ready to send to the chat.
     */
    public String generateFromExport(long chatId, String fileId, String fileName, Long fileSize, Integer requestedYear) {
        var validationError = validateDocument(chatId, fileName, fileSize);
        if (validationError != null) {
            return validationError;
        }

        log.info("Downloading Telegram chat export '{}' ({} bytes) for chat {}", fileName, fileSize, chatId);
        var rawBytes = telegramDownloadService.downloadBytes(fileId);
        var exportData = telegramExportParser.parse(rawBytes, fileName, requestedYear);

        if (exportData.totalMessages() == 0) {
            return noMessagesMessage(chatId, exportData.year());
        }

        var language = chatConfigService.getChatConfig(chatId).getLanguage();
        log.info("Generating {} year summary for chat {} ({} total messages, {} text messages, lang={})",
                exportData.year(), chatId, exportData.totalMessages(), exportData.textMessages().size(), language);

        var body = geminiSummaryService.summarizeYearExport(chatId, exportData, language);
        return yearHeader(chatId, exportData.year()) + "\n\n" + body;
    }

    public String usageInstructions(long chatId) {
        int exampleYear = TelegramExportParser.defaultTargetYear(LocalDate.now());
        return switch (resolveLang(chatId)) {
            case RU -> """
                    🎄 <b>Итоги года по экспорту чата</b>

                    1. Откройте чат в <b>Telegram Desktop</b> → меню <b>⋮</b> → <b>Экспорт истории чата</b>.
                    2. Выберите формат <b>JSON</b> (медиафайлы можно отключить, чтобы файл был небольшим).
                    3. Отправьте файл <code>result.json</code> (или заархивируйте его в <code>.zip</code>, если он больше 20 МБ) сюда с подписью <code>/yearsummary</code> — или ответьте командой <code>/yearsummary</code> на уже отправленный файл.

                    💡 Можно указать конкретный год: <code>/yearsummary %d</code>""".formatted(exampleYear);
            case UK -> """
                    🎄 <b>Підсумки року за експортом чату</b>

                    1. Відкрийте чат у <b>Telegram Desktop</b> → меню <b>⋮</b> → <b>Експорт історії чату</b>.
                    2. Оберіть формат <b>JSON</b> (медіафайли можна вимкнути, щоб файл був меншим).
                    3. Надішліть файл <code>result.json</code> (або заархівуйте його в <code>.zip</code>, якщо він більший за 20 МБ) сюди з підписом <code>/yearsummary</code> — або відповідайте командою <code>/yearsummary</code> на вже надісланий файл.

                    💡 Можна вказати конкретний рік: <code>/yearsummary %d</code>""".formatted(exampleYear);
            case EN -> """
                    🎄 <b>Year in Review from Chat Export</b>

                    1. Open the chat in <b>Telegram Desktop</b> → menu <b>⋮</b> → <b>Export chat history</b>.
                    2. Choose <b>JSON</b> format (uncheck media to keep the file small).
                    3. Send <code>result.json</code> (or zip it into a <code>.zip</code> if larger than 20 MB) here with caption <code>/yearsummary</code> — or reply <code>/yearsummary</code> to an uploaded file.

                    💡 You can also specify a year: <code>/yearsummary %d</code>""".formatted(exampleYear);
        };
    }

    public String processingMessage(long chatId, Integer requestedYear) {
        int displayYear = requestedYear != null
                ? requestedYear
                : TelegramExportParser.defaultTargetYear(LocalDate.now());
        return switch (resolveLang(chatId)) {
            case RU -> "⏳ Читаю экспорт и собираю итоги %d года, это может занять пару минут...".formatted(displayYear);
            case UK -> "⏳ Читаю експорт і збираю підсумки %d року, це може зайняти кілька хвилин...".formatted(displayYear);
            case EN -> "⏳ Reading export and generating %d Year in Review, this may take a couple of minutes..."
                    .formatted(displayYear);
        };
    }

    public String invalidYearMessage(long chatId) {
        int exampleYear = TelegramExportParser.defaultTargetYear(LocalDate.now());
        return switch (resolveLang(chatId)) {
            case RU -> "⚠️ Некорректный год. Пример: <code>/yearsummary %d</code>".formatted(exampleYear);
            case UK -> "⚠️ Некоректний рік. Приклад: <code>/yearsummary %d</code>".formatted(exampleYear);
            case EN -> "⚠️ Invalid year. Example: <code>/yearsummary %d</code>".formatted(exampleYear);
        };
    }

    public String unsupportedFileMessage(long chatId) {
        return switch (resolveLang(chatId)) {
            case RU -> "⚠️ Поддерживаются только файлы <code>result.json</code> или <code>.zip</code> с JSON-экспортом из Telegram Desktop.";
            case UK -> "⚠️ Підтримуються лише файли <code>result.json</code> або <code>.zip</code> з JSON-експортом із Telegram Desktop.";
            case EN -> "⚠️ Only <code>result.json</code> or a <code>.zip</code> archive containing a Telegram Desktop JSON export is supported.";
        };
    }

    public String fileTooLargeMessage(long chatId) {
        return switch (resolveLang(chatId)) {
            case RU -> "⚠️ Файл больше 20 МБ — Telegram не позволяет ботам скачивать такие файлы. Заархивируйте <code>result.json</code> в <code>.zip</code> (обычно сжимается в 5–10 раз) и отправьте снова.";
            case UK -> "⚠️ Файл більший за 20 МБ — Telegram не дозволяє ботам завантажувати такі файли. Заархівуйте <code>result.json</code> у <code>.zip</code> (зазвичай стискається у 5–10 разів) і надішліть знову.";
            case EN -> "⚠️ File exceeds Telegram's 20 MB bot download limit. Please compress <code>result.json</code> into a <code>.zip</code> archive and send it again.";
        };
    }

    public String noMessagesMessage(long chatId, int year) {
        return switch (resolveLang(chatId)) {
            case RU -> "📭 В этом экспорте не найдено сообщений за %d год.".formatted(year);
            case UK -> "📭 У цьому експорті не знайдено повідомлень за %d рік.".formatted(year);
            case EN -> "📭 No messages found for %d in this export.".formatted(year);
        };
    }

    public String parseErrorMessage(long chatId) {
        return switch (resolveLang(chatId)) {
            case RU -> "⚠️ Не удалось прочитать файл экспорта. Убедитесь, что это JSON-экспорт из Telegram Desktop (<code>result.json</code> или <code>.zip</code> с ним).";
            case UK -> "⚠️ Не вдалося прочитати файл експорту. Переконайтеся, що це JSON-експорт із Telegram Desktop (<code>result.json</code> або <code>.zip</code> з ним).";
            case EN -> "⚠️ Could not read the export file. Make sure it is a Telegram Desktop JSON export (<code>result.json</code> or a <code>.zip</code> containing it).";
        };
    }

    public String failureMessage(long chatId) {
        return switch (resolveLang(chatId)) {
            case RU -> "⚠️ Не удалось сформировать итоги года. Попробуйте ещё раз чуть позже.";
            case UK -> "⚠️ Не вдалося сформувати підсумки року. Спробуйте ще раз трохи пізніше.";
            case EN -> "⚠️ Failed to generate Year in Review. Please try again later.";
        };
    }

    private String yearHeader(long chatId, int year) {
        return switch (resolveLang(chatId)) {
            case RU -> "🎆 <b>Итоги %d года</b>".formatted(year);
            case UK -> "🎆 <b>Підсумки %d року</b>".formatted(year);
            case EN -> "🎆 <b>%d Year in Review</b>".formatted(year);
        };
    }

    private enum Lang { EN, RU, UK }

    private Lang resolveLang(long chatId) {
        var language = chatConfigService.getChatConfig(chatId).getLanguage();
        if (language == null) {
            return Lang.EN;
        }
        var normalized = language.trim().toLowerCase();
        if (normalized.startsWith("russ") || normalized.contains("русск")) {
            return Lang.RU;
        }
        if (normalized.startsWith("ukrain") || normalized.contains("укра")) {
            return Lang.UK;
        }
        return Lang.EN;
    }
}
