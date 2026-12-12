package ai.muse.passport;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

record PassportBatteryUsage(int percent, int spent, long batterySeconds, long previousSeconds,
                            boolean started, boolean onExternalPower) {
    static PassportBatteryUsage decode(byte[] payload) {
        if (payload.length != 12 || payload[0] != 1) return null;
        int flags = Byte.toUnsignedInt(payload[1]);
        ByteBuffer times = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        return new PassportBatteryUsage(percentage(payload[2]), percentage(payload[3]),
                Integer.toUnsignedLong(times.getInt(4)), (flags & 4) == 0 ? -1 : Integer.toUnsignedLong(times.getInt(8)),
                (flags & 1) != 0, (flags & 2) != 0);
    }

    private static int percentage(byte value) {
        int number = Byte.toUnsignedInt(value);
        return number <= 100 ? number : -1;
    }

    String summary() {
        if (!started) return "正在读取 Passport 的电量记录。";
        String remaining = percent >= 0 ? "现在还剩 " + percent + "% 电量。" : "暂时读不到当前电量。";
        String drain = spent < 0 ? "耗电量还在统计。" : spent == 0 ? "记录到的电量还没下降。"
                : "用了 " + spent + " 个百分点的电量。";
        String text = remaining + "\n\n这一轮靠电池使用和待机了 " + duration(batterySeconds) + "，" + drain;
        if (spent >= 5 && batterySeconds >= 1800) {
            text += String.format(Locale.CHINA, "平均每小时下降约 %.1f 个百分点。", spent * 3600.0 / batterySeconds);
        }
        if (previousSeconds >= 0) text += "\n\n上一轮靠电池使用和待机了 " + duration(previousSeconds) + "。";
        if (onExternalPower) text += "\n\n现在接着电，耗电统计已暂停。";
        return text;
    }

    private static String duration(long seconds) {
        if (seconds < 60) return "不到 1 分钟";
        long hours = seconds / 3600;
        long minutes = seconds / 60 % 60;
        if (hours == 0) return minutes + " 分钟";
        return hours + " 小时" + (minutes == 0 ? "" : " " + minutes + " 分钟");
    }
}
