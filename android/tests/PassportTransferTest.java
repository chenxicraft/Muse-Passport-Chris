package ai.muse.passport;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;

public final class PassportTransferTest {
    public static void main(String[] args) throws Exception {
        verifyOtaPacketSizes();
        byte[] firmware = new byte[3 * 4096 + 137];
        new Random(12).nextBytes(firmware);
        var image = Files.createTempFile("passport-ota-test-", ".bin");
        try {
            Files.write(image, firmware);
            var release = new PassportUpdates.Release(null, 6, firmware.length, new byte[32], new byte[112]);
            var progress = new ArrayList<String>();
            byte[] written = new byte[firmware.length];
            int[] offset = {0};
            int[] starts = {0};
            PassportTransfer.upload(request -> {
                if (request[0] == PassportTransfer.START) {
                    starts[0]++;
                    return new PassportTransfer.Reply(0, offset[0]);
                }
                if (request[0] != PassportTransfer.WRITE) throw new AssertionError("Unexpected command");
                int at = ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).getInt(1);
                if (at != offset[0]) throw new AssertionError("Incorrect resume offset");
                int size = request.length - 5;
                System.arraycopy(request, 5, written, at, size);
                offset[0] += size;
                if (offset[0] == 8192) throw new PassportTransfer.Disconnected();
                return new PassportTransfer.Reply(0, offset[0]);
            }, release, image.toFile(), () -> false, progress::add);
            if (starts[0] != 2 || !Arrays.equals(written, firmware)
                    || !progress.get(progress.size() - 1).contains("100%")) {
                throw new AssertionError("Resume did not preserve the complete firmware");
            }
            System.out.println("A lost write acknowledgement resumes at the device's committed offset.");
        } finally {
            Files.deleteIfExists(image);
        }
    }

    private static void verifyOtaPacketSizes() {
        byte[] frame = new byte[4101];
        new Random(34).nextBytes(frame);
        var legacy = BridgeProtocol.packets(BridgeProtocol.OTA, 1, 1, frame, 498);
        var fast = BridgeProtocol.packets(BridgeProtocol.OTA, 1, 1, frame, 498, 495);
        var smallerMtu = BridgeProtocol.packets(BridgeProtocol.OTA, 1, 1, frame, 247, 495);
        if (legacy.get(0).length != 244 || fast.get(0).length != 495 || smallerMtu.get(0).length != 244
                || fast.size() != 9 || legacy.size() != 18) {
            throw new AssertionError("Incorrect GATT limit for fast or legacy OTA writes");
        }
        var receiver = new BridgeProtocol();
        BridgeProtocol.Message assembled = null;
        for (byte[] packet : fast) assembled = receiver.feed(packet);
        if (assembled == null || !Arrays.equals(assembled.body(), frame)) {
            throw new AssertionError("Fast OTA packets did not reassemble to the original block");
        }
    }
}
