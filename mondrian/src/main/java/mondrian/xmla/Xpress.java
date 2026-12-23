/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 *
 * Copyright (c) 2026 Sergei Semenkov.  All rights reserved.
 */

package mondrian.xmla;

import java.util.Arrays;

/**
 * Compression of XML/A messages as Microsoft's clients read it: content type
 * {@code application/xml+xpress}, [MS-SSAS] sections 2.1.4 and 3.2.5 (the
 * "Plain LZ77" of [MS-XCA] 2.3).
 *
 * <p>A message is a sequence of blocks: the original size and the compressed
 * size, each 32 bits little-endian, and the data. Each block is compressed on
 * its own.</p>
 *
 * <p>Two rules come from Microsoft's client, not from the specification
 * (ADOMD.NET 19.120.4, tested 2026-12-23). It holds the size of a block in 16
 * bits. And it takes a block whose compressed size is not smaller than the
 * original one for plain data, so a block that does not shrink, such as a part
 * of a picture in base64, is written as it is, with both sizes the same.</p>
 */
public final class Xpress {

    static final int MAX_BLOCK = 65535;

    /** How far back a match may start. */
    private static final int WINDOW = 8192;
    /** How many earlier places are compared for one position. */
    private static final int MAX_TRIES = 16;
    private static final int HASH_BITS = 14;

    private final byte[] in;
    private final byte[] out;
    private int outPos;

    /** The last position with a hash, and for a position the one before it. */
    private final int[] last = new int[1 << HASH_BITS];
    private final int[] previous = new int[WINDOW];

    private Xpress(byte[] in, int blocks) {
        this.in = in;
        // Nothing but single bytes: 4 bytes of flags for each 32 of them.
        this.out = new byte[in.length + in.length / 8 + blocks * 16];
        Arrays.fill(last, -1);
    }

    /** The message as blocks of compressed data. */
    public static byte[] compress(byte[] message) {
        final int blocks = (message.length + MAX_BLOCK - 1) / MAX_BLOCK;
        final Xpress xpress = new Xpress(message, blocks);
        int start = 0;
        for (int i = 1; i <= blocks; i++) {
            final int end = (int) ((long) message.length * i / blocks);
            final int header = xpress.outPos;
            xpress.outPos += 8;
            xpress.compressBlock(start, end);
            if (xpress.outPos - header - 8 >= end - start) {
                System.arraycopy(
                    message, start, xpress.out, header + 8, end - start);
                xpress.outPos = header + 8 + end - start;
            }
            xpress.putInt(header, end - start);
            xpress.putInt(header + 4, xpress.outPos - header - 8);
            start = end;
        }
        return Arrays.copyOf(xpress.out, xpress.outPos);
    }

    private void compressBlock(int start, int end) {
        int flags = 0;
        int flagCount = 0;
        int flagPos = outPos;
        outPos += 4;
        // Where the high half of a byte is still free for a length, or -1.
        int halfByte = -1;
        int pos = start;
        while (pos < end) {
            int length = 0;
            int offset = 0;
            if (pos + 2 < end) {
                int candidate = last[hash(pos)];
                for (int tries = MAX_TRIES;
                    tries > 0 && candidate >= start
                        && pos - candidate <= WINDOW;
                    tries--)
                {
                    final int n = matchLength(candidate, pos, end, length);
                    if (n > length) {
                        length = n;
                        offset = pos - candidate;
                        if (pos + n == end) {
                            break;
                        }
                    }
                    final int before = previous[candidate % WINDOW];
                    if (before >= candidate) {
                        break;
                    }
                    candidate = before;
                }
            }
            flags <<= 1;
            final int next;
            if (length < 3) {
                out[outPos++] = in[pos];
                next = pos + 1;
            } else {
                flags |= 1;
                next = pos + length;
                halfByte = putMatch(length - 3, offset - 1, halfByte);
            }
            for (; pos < next; pos++) {
                if (pos + 2 < end) {
                    final int hash = hash(pos);
                    previous[pos % WINDOW] = last[hash];
                    last[hash] = pos;
                }
            }
            if (++flagCount == 32) {
                putInt(flagPos, flags);
                flags = 0;
                flagCount = 0;
                flagPos = outPos;
                outPos += 4;
            }
        }
        // The unused flags are ones.
        putInt(
            flagPos,
            flagCount == 0
                ? -1
                : (flags << (32 - flagCount)) | (-1 >>> flagCount));
    }

    /** How much is the same at both places; 0 if not more than {@code best}. */
    private int matchLength(int candidate, int pos, int end, int best) {
        if (best > 0 && (pos + best >= end || in[candidate + best] != in[pos + best])) {
            return 0;
        }
        int n = 0;
        while (pos + n < end && in[candidate + n] == in[pos + n]) {
            n++;
        }
        return n;
    }

    /**
     * Writes 13 bits of offset and the length: 3 bits, then 4, 8 and 16 more
     * as it needs them. A block is too short for the 32-bit form.
     */
    private int putMatch(int length, int offset, int halfByte) {
        putShort((offset << 3) | Math.min(length, 7));
        if (length < 7) {
            return halfByte;
        }
        final int half = Math.min(length - 7, 15);
        if (halfByte < 0) {
            halfByte = outPos;
            out[outPos++] = (byte) half;
        } else {
            out[halfByte] |= (byte) (half << 4);
            halfByte = -1;
        }
        if (half == 15) {
            final int rest = length - 7 - 15;
            out[outPos++] = (byte) Math.min(rest, 255);
            if (rest >= 255) {
                putShort(length);
            }
        }
        return halfByte;
    }

    private int hash(int pos) {
        final int three =
            (in[pos] & 0xFF) << 16
            | (in[pos + 1] & 0xFF) << 8
            | (in[pos + 2] & 0xFF);
        return (three * 0x9E3779B1) >>> (32 - HASH_BITS);
    }

    private void putShort(int value) {
        out[outPos++] = (byte) value;
        out[outPos++] = (byte) (value >> 8);
    }

    private void putInt(int at, int value) {
        out[at] = (byte) value;
        out[at + 1] = (byte) (value >> 8);
        out[at + 2] = (byte) (value >> 16);
        out[at + 3] = (byte) (value >> 24);
    }
}

// End Xpress.java
