package com.muleguard.training;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Preprocesses IBM AML {@code data/HI-Small_Trans.csv} into a cleaned,
 * currency-normalized, chronologically sorted {@code data/cleaned_sorted.csv}.
 * <p>
 * Preserves raw bank IDs ({@code "BANK_" + origBank}) without modulo bucketing,
 * trims rows strictly to {@code timestamp <= 2022-09-10 23:59}, and drops self-loops.
 */
public class IbmAmlPreprocessor {

    private static final String DEFAULT_INPUT = "data/HI-Small_Trans.csv";
    private static final String DEFAULT_OUTPUT = "data/cleaned_sorted.csv";

    private static final long MAX_EPOCH_SEC =
            LocalDateTime.of(2022, 9, 10, 23, 59, 59).toEpochSecond(ZoneOffset.UTC);

    private static final DateTimeFormatter FMT_SLASH_MIN = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm");
    private static final DateTimeFormatter FMT_SLASH_SEC = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");
    private static final DateTimeFormatter FMT_DASH_MIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter FMT_DASH_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Map<String, Double> APPROX_TO_INR = Map.ofEntries(
            Map.entry("Australian Dollar", 51.9847),
            Map.entry("Bitcoin", 872663.3062),
            Map.entry("Brazil Real", 13.0070),
            Map.entry("Canadian Dollar", 55.6689),
            Map.entry("Euro", 86.0605),
            Map.entry("Mexican Peso", 3.4737),
            Map.entry("Ruble", 0.9440),
            Map.entry("Rupee", 1.0000),
            Map.entry("Saudi Riyal", 19.5793),
            Map.entry("Shekel", 21.7483),
            Map.entry("Swiss Franc", 80.2667),
            Map.entry("UK Pound", 94.8644),
            Map.entry("US Dollar", 73.4440),
            Map.entry("Yen", 0.6968),
            Map.entry("Yuan", 10.9657)
    );

    private record CleanedRow(
            long epochSec,
            String fromBank,
            String fromAccount,
            String toBank,
            String toAccount,
            double amountInr,
            int isLaundering) {
    }

    public static void main(String[] args) throws IOException {
        Path inputPath = Path.of(args.length > 0 ? args[0] : DEFAULT_INPUT);
        Path outputPath = Path.of(args.length > 1 ? args[1] : DEFAULT_OUTPUT);

        if (!Files.exists(inputPath)) {
            throw new IllegalStateException("Input file not found: " + inputPath.toAbsolutePath());
        }

        long totalRead = 0L;
        long trimmedAfterCutoff = 0L;
        long droppedSelfLoops = 0L;
        long droppedMalformed = 0L;
        long positives = 0L;

        Map<String, String> bankInternPool = new HashMap<>();
        List<CleanedRow> rows = new ArrayList<>(1_000_000);

        System.out.println("Reading " + inputPath + " ...");
        try (BufferedReader reader = Files.newBufferedReader(inputPath, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null) {
                throw new IllegalStateException("Empty CSV file: " + inputPath);
            }

            String line;
            while ((line = reader.readLine()) != null) {
                totalRead++;
                String[] cols = line.split(",", -1);
                if (cols.length < 11) {
                    droppedMalformed++;
                    continue;
                }

                long epochSec = parseEpochSec(cols[0].trim());
                if (epochSec < 0L) {
                    droppedMalformed++;
                    continue;
                }
                if (epochSec > MAX_EPOCH_SEC) {
                    trimmedAfterCutoff++;
                    continue;
                }

                String fromBank = bankInternPool.computeIfAbsent(cols[1].trim(), b -> "BANK_" + b);
                String fromAccount = cols[2].trim();
                String toBank = bankInternPool.computeIfAbsent(cols[3].trim(), b -> "BANK_" + b);
                String toAccount = cols[4].trim();

                if (fromBank.equals(toBank) && fromAccount.equals(toAccount)) {
                    droppedSelfLoops++;
                    continue;
                }

                double rawAmount = parseDoubleOrDefault(cols[7].trim(), 0.0);
                String currency = cols[8].trim();
                double rate = APPROX_TO_INR.getOrDefault(currency, 1.0);
                double amountInr = rawAmount * rate;
                int isLaundering = "1".equals(cols[10].trim()) ? 1 : 0;
                if (isLaundering == 1) {
                    positives++;
                }

                rows.add(new CleanedRow(epochSec, fromBank, fromAccount, toBank, toAccount, amountInr, isLaundering));
            }
        }

        System.out.println("Sorting " + rows.size() + " rows chronologically...");
        rows.sort(Comparator.comparingLong(CleanedRow::epochSec));

        Files.createDirectories(outputPath.getParent());
        try (BufferedWriter writer = Files.newBufferedWriter(outputPath, StandardCharsets.UTF_8)) {
            writer.write("epochSec,fromBank,fromAccount,toBank,toAccount,amountInr,isLaundering\n");
            for (CleanedRow r : rows) {
                writer.write(r.epochSec() + "," + r.fromBank() + "," + r.fromAccount()
                        + "," + r.toBank() + "," + r.toAccount()
                        + "," + String.format(java.util.Locale.US, "%.2f", r.amountInr())
                        + "," + r.isLaundering() + "\n");
            }
        }

        System.out.printf("Done! Read=%d, Kept=%d (Positives=%d), TrimmedAfterCutoff=%d, SelfLoops=%d, Malformed=%d, DistinctBanks=%d%n",
                totalRead, rows.size(), positives, trimmedAfterCutoff, droppedSelfLoops, droppedMalformed, bankInternPool.size());
        System.out.println("Wrote " + outputPath);
    }

    private static long parseEpochSec(String ts) {
        for (DateTimeFormatter fmt : new DateTimeFormatter[]{FMT_SLASH_MIN, FMT_SLASH_SEC, FMT_DASH_MIN, FMT_DASH_SEC}) {
            try {
                return LocalDateTime.parse(ts, fmt).toEpochSecond(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                // Try next pattern
            }
        }
        return -1L;
    }

    private static double parseDoubleOrDefault(String s, double fallback) {
        if (s.isEmpty()) {
            return fallback;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
