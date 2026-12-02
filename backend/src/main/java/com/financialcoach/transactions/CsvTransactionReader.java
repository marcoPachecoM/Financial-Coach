package com.financialcoach.transactions;

import com.financialcoach.categorization.CategoryGroup;
import com.financialcoach.shared.Money;
import com.financialcoach.shared.error.ApiFieldError;
import com.financialcoach.shared.error.ValidationException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

/**
 * Reads and validates an uploaded CSV file without touching the database. Either every row is
 * valid and all of them are returned, or a {@link CsvInvalidRowsException} lists the errors of
 * every invalid row (the import is all or nothing). Problems with the file as a whole (encoding,
 * header, broken quoting) are a {@link ValidationException} on the {@code file} field.
 */
final class CsvTransactionReader {

    /** Exact header of the contract, in order. */
    static final List<String> HEADER = List.of(
            "Type", "Date", "Time", "Name", "Amount", "Category Group", "Category", "Account", "Notes");
    /** Optional last column (V9): tag names separated by ";". Files without it stay valid. */
    static final String TAGS = "Tags";
    static final List<String> HEADER_WITH_TAGS = java.util.stream.Stream
            .concat(HEADER.stream(), java.util.stream.Stream.of(TAGS)).toList();

    /** Caps the response size when a whole file is wrong; the detail still gives the total. */
    static final int MAX_REPORTED_ERRORS = 100;

    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            strict("uuuu-MM-dd H:mm[:ss]"),
            strict("d/M/uuuu H:mm[:ss]"),
            strict("d/M/uu H:mm[:ss]"),
            strict("d/M/uuuu h:mm[:ss] a"),
            strict("d/M/uu h:mm[:ss] a"));

    /** Collapses repeated spaces, including NBSP and narrow NBSP inserted by spreadsheets. */
    private static final Pattern WHITESPACE = Pattern.compile("[\\s\\u00A0\\u202F]+");
    /** Matches trailing "a.m.", "a. m.", "am", "p.m.", "p. m.", "pm" (case-insensitive). */
    private static final Pattern MERIDIEM = Pattern.compile("(?i)\\s+([ap])(?:\\.\\s*m\\.|m)$");

    private static DateTimeFormatter strict(String pattern) {
        return DateTimeFormatter.ofPattern(pattern, Locale.US).withResolverStyle(ResolverStyle.STRICT);
    }

    private static final Pattern SIGNED_AMOUNT = Pattern.compile(Money.SIGNED_PATTERN);

    private static final CSVFormat FORMAT = CSVFormat.RFC4180.builder()
            .setIgnoreEmptyLines(true)
            .get();

    private static final char BYTE_ORDER_MARK = '﻿';

    private CsvTransactionReader() {
    }

    static List<CsvRow> read(byte[] content) {
        String text = decodeUtf8(content);
        if (!text.isEmpty() && text.charAt(0) == BYTE_ORDER_MARK) {
            text = text.substring(1); // Excel adds it when saving as "CSV UTF-8".
        }
        if (text.isBlank()) {
            throw new ValidationException("file", "must not be empty");
        }

        List<CsvRow> rows = new ArrayList<>();
        List<ApiFieldError> errors = new ArrayList<>();
        int invalidRows = 0;

        try (CSVParser parser = CSVParser.parse(text, FORMAT)) {
            Iterator<CSVRecord> records = parser.iterator();
            boolean hasTags = checkHeader(records.next());
            int columns = hasTags ? HEADER_WITH_TAGS.size() : HEADER.size();
            int rowNumber = 0;
            while (records.hasNext()) {
                rowNumber++;
                List<ApiFieldError> rowErrors = new ArrayList<>();
                CsvRow row = parseRow(rowNumber, records.next(), columns, rowErrors);
                if (rowErrors.isEmpty()) {
                    rows.add(row);
                } else {
                    invalidRows++;
                    errors.addAll(rowErrors);
                }
            }
        } catch (UncheckedIOException | IOException e) {
            // Commons CSV reports broken quoting (e.g. a quote that is never closed) this way.
            throw new ValidationException("file", "is not a valid CSV file (check the quotes).");
        }

        if (invalidRows > 0) {
            throw new CsvInvalidRowsException(describe(invalidRows, errors.size()),
                    errors.subList(0, Math.min(errors.size(), MAX_REPORTED_ERRORS)));
        }
        return rows;
    }

    private static String decodeUtf8(byte[] content) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new ValidationException("file", "must be UTF-8 encoded.");
        }
    }

    /** True when the file has the optional Tags column. */
    private static boolean checkHeader(CSVRecord header) {
        List<String> names = header.stream().map(String::strip).toList();
        if (matches(names, HEADER)) {
            return false;
        }
        if (matches(names, HEADER_WITH_TAGS)) {
            return true;
        }
        throw new ValidationException("file",
                "header must be: " + String.join(", ", HEADER) + " (optionally followed by " + TAGS + ")");
    }

    private static boolean matches(List<String> names, List<String> expected) {
        return names.size() == expected.size()
                && IntStream.range(0, expected.size()).allMatch(i -> expected.get(i).equalsIgnoreCase(names.get(i)));
    }

    /** Collects every problem of the row in {@code errors}; the returned row is only valid if none. */
    private static CsvRow parseRow(int row, CSVRecord record, int columns, List<ApiFieldError> errors) {
        if (record.size() != columns) {
            errors.add(new ApiFieldError(row, "row",
                    "Expected %d columns, found %d.".formatted(columns, record.size())));
            return null;
        }

        TransactionType type = parseType(row, text(record, "Type"), errors);
        LocalDateTime occurredAt = parseDate(row, text(record, "Date"), errors);
        // "Time" is ignored: "Date" already contains the time.
        // Text fields undo the export's protection against formula injection (see CsvFormulas).
        String name = required(row, "Name", CsvFormulas.unescape(text(record, "Name")), 255, errors);
        BigDecimal amount = parseAmount(row, text(record, "Amount"), errors);
        CategoryGroup categoryGroup = parseCategoryGroup(row, text(record, "Category Group"), errors);
        String category = optional(row, "Category", CsvFormulas.unescape(text(record, "Category")), 100, errors);
        String account = required(row, "Account", CsvFormulas.unescape(text(record, "Account")), 100, errors);
        String notes = optional(row, "Notes", CsvFormulas.unescape(text(record, "Notes")), 1000, errors);

        List<String> tags = columns > HEADER.size() ? parseTags(row, text(record, TAGS), errors) : List.of();

        if (amount != null && amount.signum() == 0) {
            fail(row, "Amount", "must not be zero", errors);
        }
        // Same order as the columns, so the zero error sits next to the other Amount errors.
        errors.sort(Comparator.comparingInt(error -> HEADER_WITH_TAGS.indexOf(error.field())));
        return new CsvRow(row, type, occurredAt, name, signedByType(type, amount), categoryGroup, category,
                account, notes, tags);
    }

    /** The stripped value of a column; empty string when blank. */
    private static String text(CSVRecord record, String column) {
        return record.get(HEADER_WITH_TAGS.indexOf(column)).strip();
    }

    /** "work; trip cancun" → [work, trip cancun]; same rules as the API (TagService). */
    private static List<String> parseTags(int row, String value, List<ApiFieldError> errors) {
        List<String> names = java.util.Arrays.stream(CsvFormulas.unescape(value).split(";"))
                .filter(name -> !name.isBlank())
                .toList();
        try {
            return TagService.validate(TAGS, names);
        } catch (ValidationException e) {
            e.errors().forEach(error -> errors.add(new ApiFieldError(row, TAGS, error.message())));
            return List.of();
        }
    }

    private static TransactionType parseType(int row, String value, List<ApiFieldError> errors) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "expense" -> TransactionType.EXPENSE;
            case "income" -> TransactionType.INCOME;
            case "" -> fail(row, "Type", "Type is required.", errors);
            default -> fail(row, "Type", "must be Expense or Income.", errors);
        };
    }

    private static LocalDateTime parseDate(int row, String value, List<ApiFieldError> errors) {
        if (value.isEmpty()) {
            return fail(row, "Date", "Date is required.", errors);
        }
        String normalized = normalizeDate(value);
        for (DateTimeFormatter format : DATE_FORMATS) {
            try {
                return LocalDateTime.parse(normalized, format);
            } catch (DateTimeParseException ignored) {
                // Try the next accepted format.
            }
        }
        return fail(row, "Date",
                "must be a valid date in yyyy-MM-dd HH:mm[:ss] or dd/MM/yy(yy) HH:mm[:ss] / h:mm[:ss] a.m./p.m. format (day/month/year).",
                errors);
    }

    /** "25/11/2026  3:58:00 p.m." or "5/1/2026 3:58\u00A0a.\u00A0m." → "25/11/2026 3:58:00 PM". */
    private static String normalizeDate(String value) {
        String collapsed = WHITESPACE.matcher(value).replaceAll(" ").trim();
        return MERIDIEM.matcher(collapsed)
                .replaceFirst(match -> " " + match.group(1).toUpperCase(Locale.ROOT) + "M");
    }

    /**
     * Type is the source of truth in a CSV: the sign of Amount is ignored. Bank exports use the
     * opposite convention (expenses negative), so both "-232.5" and "232.5" are a 232.50 expense.
     * The result follows the API rule: EXPENSE positive, INCOME negative.
     */
    private static BigDecimal signedByType(TransactionType type, BigDecimal amount) {
        if (type == null || amount == null) {
            return amount;
        }
        return type == TransactionType.EXPENSE ? amount.abs() : amount.abs().negate();
    }

    private static BigDecimal parseAmount(int row, String value, List<ApiFieldError> errors) {
        if (value.isEmpty()) {
            return fail(row, "Amount", "Amount is required.", errors);
        }
        if (!SIGNED_AMOUNT.matcher(value).matches()) {
            return fail(row, "Amount", Money.SIGNED_MESSAGE, errors);
        }
        return Money.parse(value);
    }

    private static CategoryGroup parseCategoryGroup(int row, String value, List<ApiFieldError> errors) {
        if (value.isEmpty()) {
            return null;
        }
        try {
            return CategoryGroup.fromLabel(value);
        } catch (IllegalArgumentException e) {
            return fail(row, "Category Group", "Unknown category group.", errors);
        }
    }

    private static String required(int row, String column, String value, int maxLength, List<ApiFieldError> errors) {
        if (value.isEmpty()) {
            return fail(row, column, column + " is required.", errors);
        }
        return optional(row, column, value, maxLength, errors);
    }

    private static String optional(int row, String column, String value, int maxLength, List<ApiFieldError> errors) {
        if (value.length() > maxLength) {
            return fail(row, column, "must be at most %d characters.".formatted(maxLength), errors);
        }
        return value.isEmpty() ? null : value;
    }

    private static <T> T fail(int row, String column, String message, List<ApiFieldError> errors) {
        errors.add(new ApiFieldError(row, column, message));
        return null;
    }

    private static String describe(int invalidRows, int errorCount) {
        String rows = invalidRows == 1 ? "1 row has errors." : invalidRows + " rows have errors.";
        String truncated = errorCount > MAX_REPORTED_ERRORS
                ? " Only the first %d errors are listed.".formatted(MAX_REPORTED_ERRORS)
                : "";
        return rows + " Nothing was imported." + truncated;
    }
}
