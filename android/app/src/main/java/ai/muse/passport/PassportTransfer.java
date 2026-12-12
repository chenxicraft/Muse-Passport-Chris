package ai.muse.passport;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.Arrays;
import java.util.zip.Deflater;

final class PassportTransfer {
    static final int START=1, WRITE=2, FINISH=3, CANCEL=4, STATUS=5;
    static final int WRITE_MORE=6, WRITE_MORE_LZ4=7, WRITE_LZ4=8;
    static final int WRITE_MORE_DEFLATE=9, WRITE_DEFLATE=10;
    static final int BLOCK=4096, MAX_WINDOW=4;
    static final int OFFSET_MISMATCH=7;
    static final int VERIFY_PENDING=10;
    record Reply(int code, int value) {}
    interface Link {
        Reply exchange(byte[] request) throws Exception;
        default int windowBlocks() { return 1; }
        default boolean supportsDeflate() { return false; }
        default Reply writeWindow(byte[][] requests) throws Exception { return exchange(requests[0]); }
    }
    static final class Disconnected extends IOException {
        Disconnected() { super("Passport 蓝牙连接中断"); }
    }

    static Reply decode(byte[] data, int op) throws IOException {
        if (data.length != 6 || (data[0] & 255) != op) throw new IOException("设备更新应答无效");
        return new Reply(data[1] & 255, ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(2));
    }

    private static int ok(Reply reply) throws IOException {
        if (reply.code == 0) return reply.value;
        String[] messages = {"", "设备拒绝更新请求", "设备拒绝签名", "固件版本过旧",
            "设备正忙，请结束对话后再试", "请将 Passport 充至 30% 或接电后再试",
            "设备写入失败", "设备写入位置不匹配", "固件还未传完", "设备拒绝固件文件", "设备正在验证新固件"};
        throw new IOException(reply.code > 0 && reply.code < messages.length ? messages[reply.code] : "设备更新失败");
    }

    static void upload(Link link, PassportUpdates.Release release, File file, BooleanSupplier cancel,
                       Consumer<String> progress) throws Exception {
        byte[] open = new byte[1 + release.manifest().length];
        open[0] = START;
        System.arraycopy(release.manifest(), 0, open, 1, release.manifest().length);
        Lz4Block compressor = new Lz4Block();
        Deflater deflater = new Deflater(3, true);
        long retryUntil = 0;
        long transferStarted = 0;
        int initialOffset = 0;
        int displayed = -1;
        progress.accept("正在准备 Passport 写入空间…");
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            for (;;) {
                if (cancel.getAsBoolean()) throw new InterruptedException();
                try {
                    int offset = ok(link.exchange(open));
                    if (offset < 0 || offset > release.size()) throw new IOException("设备续传位置无效");
                    if (transferStarted == 0) {
                        transferStarted = System.nanoTime();
                        initialOffset = offset;
                    }
                    in.seek(offset);
                    while (offset < release.size()) {
                        if (cancel.getAsBoolean()) throw new InterruptedException();
                        int limit = Math.max(1, Math.min(MAX_WINDOW, link.windowBlocks()));
                        boolean deflate = limit > 1 && link.supportsDeflate();
                        int count = Math.min(limit, (release.size() - offset + BLOCK - 1) / BLOCK);
                        byte[][] frames = new byte[count][];
                        int expected = offset;
                        for (int i=0; i<count; i++) {
                            int length = Math.min(BLOCK, release.size() - expected);
                            byte[] data = new byte[length];
                            in.readFully(data);
                            frames[i] = writeFrame(expected, data, i+1<count, limit>1 ? compressor : null,
                                    deflate ? deflater : null);
                            expected += length;
                        }
                        int next = ok(link.writeWindow(frames));
                        if (next != expected) throw new IOException("设备收包不完整");
                        offset = next;
                        retryUntil = 0;
                        int pct = offset * 100 / release.size();
                        if (pct != displayed) {
                            displayed = pct;
                            long elapsed = System.nanoTime() - transferStarted;
                            long rate = elapsed < 1_000_000_000L ? 0
                                    : (offset - initialOffset) * 1_000_000L / elapsed;
                            progress.accept("正在写入 Passport · " + pct + "%"
                                    + (rate > 0 ? " · " + rate + " KB/s" : ""));
                        }
                    }
                    return;
                } catch (Disconnected error) {
                    long now = System.nanoTime();
                    if (retryUntil == 0) retryUntil = now + 65_000_000_000L;
                    if (now >= retryUntil) throw error;
                    progress.accept("蓝牙中断，正在重连并续传…");
                    Thread.sleep(1200);
                }
            }
        } finally {
            deflater.end();
        }
    }

    private static byte[] writeFrame(int offset, byte[] data, boolean more, Lz4Block compressor, Deflater deflater) {
        byte[] compressed = compressor == null ? null : compressor.compress(data);
        int op = compressed == null ? (more ? WRITE_MORE : WRITE) : (more ? WRITE_MORE_LZ4 : WRITE_LZ4);
        if (deflater != null && data.length > 8) {
            int limit = compressed == null ? data.length - 2 : compressed.length;
            byte[] candidate = new byte[limit];
            deflater.reset();
            deflater.setInput(data);
            deflater.finish();
            int size = deflater.deflate(candidate);
            if (deflater.finished() && size < limit) {
                compressed = Arrays.copyOf(candidate, size);
                op = more ? WRITE_MORE_DEFLATE : WRITE_DEFLATE;
            }
        }
        ByteBuffer frame = ByteBuffer.allocate(compressed == null ? 5 + data.length : 7 + compressed.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        frame.put((byte)op).putInt(offset);
        if (compressed == null) frame.put(data);
        else frame.putShort((short)data.length).put(compressed);
        return frame.array();
    }

    static void commit(Link link) throws Exception {
        try { ok(link.exchange(new byte[]{FINISH})); }
        catch (Disconnected expected) { /* Reboot can arrive before the final response. Verify the new boot. */ }
    }
}
