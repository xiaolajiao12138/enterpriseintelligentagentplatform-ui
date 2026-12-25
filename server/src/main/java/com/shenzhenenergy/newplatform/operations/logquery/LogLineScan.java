package com.shenzhenenergy.newplatform.operations.logquery;

import com.shenzhenenergy.newplatform.operations.logquery.LogQueryCursors.Phase;
import com.shenzhenenergy.newplatform.operations.logquery.LogQueryCursors.Position;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * 按字节块读取已换行的 UTF-8 物理行。位置始终能继续读当前快照。
 */
final class LogLineScan {
    private static final int BLOCK_SIZE = 32 * 1024;
    private static final int MAX_LINE_BYTES = 64 * 1024;
    private final FileChannel file;
    private final long end;
    private final boolean reverse;
    private final int byteLimit;
    private final ByteBuffer block = ByteBuffer.allocate(BLOCK_SIZE);
    private final ByteArrayOutputStream lineBytes = new ByteArrayOutputStream(256);
    private long blockStart = -1;
    private long offset;
    private long lineNumber;
    private Phase phase;
    private int scannedBytes;
    private boolean blocked;
    private Long completeTailEnd;

    LogLineScan(FileChannel file, long end, boolean reverse, Position start, int byteLimit) {
        this.file = file;
        this.end = end;
        this.reverse = reverse;
        this.byteLimit = byteLimit;
        this.offset = start.offset();
        this.lineNumber = start.line();
        this.phase = start.phase();
        block.limit(0);
    }

    Line next() throws IOException {
        if (phase == Phase.TAIL_END && !seekCompleteTailEnd()) return null;
        if (reverse ? offset == 0 : offset == end) return null;

        long start = offset;
        boolean truncated = phase == Phase.LONG_LINE;
        lineBytes.reset();
        if (reverse && !truncated) {
            int delimiter = readByte();
            if (delimiter == -1) return null;
            if (delimiter != '\n') throw new EOFException();
        }
        for (int value; (value = readByte()) != -1; ) {
            if (value == '\n') {
                if (reverse) offset++;
                return complete(start, truncated);
            }
            if (!truncated) {
                if (lineBytes.size() == MAX_LINE_BYTES) truncated = true;
                else lineBytes.write(value);
            }
        }
        if (reverse && offset == 0) return complete(start, truncated);

        // 跨预算的长行已确定只展示占位。短行从行首重读，保留跨块和后续追加的 UTF-8 字节。
        if (truncated) phase = Phase.LONG_LINE;
        else offset = start;
        return null;
    }

    Position position() {
        return new Position(offset, lineNumber, phase);
    }

    Long completeTailEnd() {
        return completeTailEnd;
    }

    int scannedBytes() {
        return scannedBytes;
    }

    boolean blocked() {
        return blocked;
    }

    private boolean seekCompleteTailEnd() throws IOException {
        for (int value; (value = readByte()) != -1; ) {
            if (value == '\n') {
                completeTailEnd = ++offset;
                phase = Phase.LINE_START;
                return true;
            }
        }
        if (!blocked) completeTailEnd = 0L;
        return false;
    }

    private Line complete(long start, boolean truncated) {
        phase = Phase.LINE_START;
        if (!reverse) lineNumber++;
        long position = reverse ? offset : start;
        if (truncated) return new Line(position, "[日志行超过 64 KiB，内容已截断]", true);

        byte[] bytes = lineBytes.toByteArray();
        if (reverse) {
            for (int left = 0, right = bytes.length - 1; left < right; left++, right--) {
                byte value = bytes[left];
                bytes[left] = bytes[right];
                bytes[right] = value;
            }
        }
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') length--;
        return new Line(position, new String(bytes, 0, length, StandardCharsets.UTF_8), false);
    }

    private int readByte() throws IOException {
        long index = reverse ? offset - 1 : offset;
        if (index < 0 || index >= end) return -1;
        if (index < blockStart || index >= blockStart + block.limit()) {
            int available = byteLimit - scannedBytes;
            if (available == 0) {
                blocked = true;
                return -1;
            }
            int length = (int) Math.min(Math.min(BLOCK_SIZE, available), reverse ? index + 1 : end - index);
            blockStart = reverse ? index + 1 - length : index;
            block.clear().limit(length);
            while (block.hasRemaining()) {
                if (file.read(block, blockStart + block.position()) <= 0) throw new EOFException();
            }
            block.flip();
            scannedBytes += length;
        }
        offset += reverse ? -1 : 1;
        return Byte.toUnsignedInt(block.get((int) (index - blockStart)));
    }

    record Line(long offset, String text, boolean truncated) {
    }
}
