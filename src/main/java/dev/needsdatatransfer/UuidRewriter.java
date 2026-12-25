package dev.needsdatatransfer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Replaces references to the source account with the target account. */
final class UuidRewriter {

    final String sourceDashed;
    final String targetDashed;
    final String sourcePlain;
    final String targetPlain;
    private final PlayerRef source;
    private final PlayerRef target;

    UuidRewriter(PlayerRef source, PlayerRef target) {
        this.source = source;
        this.target = target;
        this.sourceDashed = source.uuid().toString();
        this.targetDashed = target.uuid().toString();
        this.sourcePlain = sourceDashed.replace("-", "");
        this.targetPlain = targetDashed.replace("-", "");
    }

    String text(String input) {
        String result = replaceIgnoreCase(input, sourceDashed, targetDashed);
        return replaceIgnoreCase(result, sourcePlain, targetPlain);
    }

    private static String replaceIgnoreCase(String input, String from, String to) {
        return Pattern.compile(Pattern.quote(from), Pattern.CASE_INSENSITIVE)
                .matcher(input)
                .replaceAll(Matcher.quoteReplacement(to));
    }

    boolean isSourceId(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.equals(sourceDashed) || lower.equals(sourcePlain);
    }

    String targetIdFor(String sourceKey) {
        return sourceKey.length() == 36 ? targetDashed : targetPlain;
    }

    /**
     * Rewrites uncompressed NBT. A UUID is stored either as 16 bytes (int array)
     * or as 36 characters, so every replacement keeps the same length.
     */
    byte[] nbt(byte[] data) {
        byte[] result = data.clone();
        replaceBytes(result, binary(source), binary(target));
        replaceBytes(result, ascii(sourceDashed), ascii(targetDashed));
        return result;
    }

    private static byte[] binary(PlayerRef ref) {
        return ByteBuffer.allocate(16)
                .putLong(ref.uuid().getMostSignificantBits())
                .putLong(ref.uuid().getLeastSignificantBits())
                .array();
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static void replaceBytes(byte[] data, byte[] from, byte[] to) {
        outer:
        for (int i = 0; i <= data.length - from.length; i++) {
            for (int j = 0; j < from.length; j++) {
                if (data[i + j] != from[j]) {
                    continue outer;
                }
            }
            System.arraycopy(to, 0, data, i, to.length);
            i += from.length - 1;
        }
    }
}
