package ai.muse.passport;

import java.util.Arrays;

/** Encodes independent firmware blocks in the standard LZ4 block format. */
final class Lz4Block {
    private final int[] last = new int[4096];

    byte[] compress(byte[] input) {
        Arrays.fill(last, -1);
        byte[] out = new byte[input.length + input.length / 255 + 16];
        int end = 0;
        int anchor = 0;
        for (int at = 0; at <= input.length - 12;) {
            int word = word(input, at);
            int slot = (word * 0x9e3779b1) >>> 20;
            int match = last[slot];
            last[slot] = at;
            if (match < 0 || word != word(input, match)) {
                at++;
                continue;
            }
            int length = 4;
            // Leave at least five final literals for standard LZ4 decoders.
            while (at + length < input.length - 5 && input[at + length] == input[match + length]) length++;
            int literals = at - anchor;
            int token = end++;
            out[token] = (byte)((Math.min(literals, 15) << 4) | Math.min(length - 4, 15));
            if (literals >= 15) end = extraLength(out, end, literals - 15);
            System.arraycopy(input, anchor, out, end, literals);
            end += literals;
            int offset = at - match;
            out[end++] = (byte) offset;
            out[end++] = (byte)(offset >>> 8);
            if (length - 4 >= 15) end = extraLength(out, end, length - 19);
            anchor = at += length;
        }
        int literals = input.length - anchor;
        out[end++] = (byte)(Math.min(literals, 15) << 4);
        if (literals >= 15) end = extraLength(out, end, literals - 15);
        System.arraycopy(input, anchor, out, end, literals);
        end += literals;
        // The OTA header adds two bytes to a compressed block.
        return end + 2 < input.length ? Arrays.copyOf(out, end) : null;
    }

    private static int extraLength(byte[] out, int pos, int length) {
        while (length >= 255) {
            out[pos++] = (byte)255;
            length -= 255;
        }
        out[pos++] = (byte)length;
        return pos;
    }

    private static int word(byte[] b, int at) {
        return (b[at] & 255) | ((b[at + 1] & 255) << 8) | ((b[at + 2] & 255) << 16) | (b[at + 3] << 24);
    }
}
