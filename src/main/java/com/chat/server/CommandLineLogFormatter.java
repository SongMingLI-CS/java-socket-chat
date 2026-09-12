package com.chat.server;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;

/**
 * 命令行日志格式化器（CommandLineLogFormatter）。
 *
 * <p>默认的 {@code SimpleFormatter} 输出两行（首行是类名方法名，次行是消息体），
 * 在观察聊天服务运行状态时非常难读。本格式化器把每条日志压缩为一行：</p>
 * <pre>
 * 2026-09-10 12:00:00.123 INFO  [c.c.s.ServerMain] 已注册 18 个消息处理器
 * </pre>
 *
 * <p>异常堆栈会另起若干行输出（保留完整堆栈便于定位，但不与业务日志混排）。
 * 日志中<b>不包含</b>口令与令牌：{@link com.chat.config.ProjectConfig#mask} 会在
 * 打印配置时统一脱敏。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class CommandLineLogFormatter extends Formatter {

    /** 时间格式。 */
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    @Override
    public String format(LogRecord record) {
        StringBuilder sb = new StringBuilder(160);
        sb.append(LocalDateTime.now().format(TIME_FORMAT))
                .append(' ')
                .append(String.format("%-7s", record.getLevel().getName()))
                .append(" [").append(shortName(record.getLoggerName())).append("] ")
                .append(formatMessage(record))
                .append(System.lineSeparator());
        if (record.getThrown() != null) {
            StringWriter writer = new StringWriter();
            record.getThrown().printStackTrace(new PrintWriter(writer));
            sb.append(writer);
        }
        return sb.toString();
    }

    /**
     * 把全限定类名压缩为首字母缩写，例如
     * {@code com.chat.server.ServerMain} → {@code c.c.s.ServerMain}。
     *
     * @param loggerName logger 名称
     * @return 缩写名称
     */
    private static String shortName(String loggerName) {
        if (loggerName == null || loggerName.isEmpty()) {
            return "-";
        }
        String[] parts = loggerName.split("\\.");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (!parts[i].isEmpty()) {
                sb.append(parts[i].charAt(0)).append('.');
            }
        }
        return sb.append(parts[parts.length - 1]).toString();
    }
}
