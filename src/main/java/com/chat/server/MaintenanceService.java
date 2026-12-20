package com.chat.server;

import com.chat.config.ProjectConfig;
import com.chat.dao.MessageDao;
import com.chat.dao.UserTokenDao;

import java.time.LocalDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 后台维护任务（MaintenanceService）。
 *
 * <p>数据库里的两类数据会随时间无限增长，若不清理最终会拖慢查询甚至撑满磁盘：</p>
 * <ol>
 *     <li><b>过期登录令牌</b>（{@code login_sessions}）：用户登出或长期不活跃后
 *         这些行就没有任何价值，需定期物理删除；</li>
 *     <li><b>陈年聊天记录</b>（{@code messages}）：启用归档后，已读且超过保留期的私聊消息会被
 *         搬入 {@code messages_archive}（按 {@code msg_id} 分区），
 *         使主表体积与索引深度保持稳定。</li>
 * </ol>
 *
 * <p>任务通过 {@link ScheduledExecutorService} 以固定间隔运行，线程为守护线程，
 * 因此不会阻塞 JVM 退出；停机钩子会显式调用 {@link #stop()} 做优雅关闭。</p>
 *
 * <p><b>安全约定：</b>归档只搬移「已读」消息，且整个过程在一个事务内完成
 * （见 {@link MessageDao#archiveReadMessages}）。任何异常都只记录日志、
 * 不影响主流程——维护任务是辅助角色，绝不能把主服务带崩。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class MaintenanceService {

    private static final Logger LOGGER = Logger.getLogger(MaintenanceService.class.getName());

    /** 令牌清理间隔（分钟）。 */
    private static final long TOKEN_SWEEP_MINUTES = 30L;


    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(
            1, new MaintenanceThreadFactory());

    private final UserTokenDao userTokenDao = new UserTokenDao();

    private final MessageDao messageDao = new MessageDao();

    /**
     * 启动后台任务。
     */
    public void start() { start(null); }

    public void start(Runnable sample) {
        int interval = ProjectConfig.getInt("chat.server.sampleSeconds", 0);
        if (sample != null && interval > 0) {
            scheduler.scheduleWithFixedDelay(sample, interval, interval, TimeUnit.SECONDS);
        }
        scheduler.scheduleWithFixedDelay(() -> SessionManager.getInstance().reconcile(), 15, 15, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::sweepTokens,
                TOKEN_SWEEP_MINUTES, TOKEN_SWEEP_MINUTES, TimeUnit.MINUTES);
        if (ProjectConfig.getBoolean("chat.maintenance.archiveEnabled", false)) {
            int seconds = ProjectConfig.getInt("chat.maintenance.archiveIntervalSeconds", 3600);
            scheduler.scheduleWithFixedDelay(this::archiveMessages, seconds, seconds, TimeUnit.SECONDS);
            LOGGER.info("后台维护已启动：令牌清理每 " + TOKEN_SWEEP_MINUTES
                    + " 分钟，聊天记录归档每 " + seconds + " 秒");
        } else {
            LOGGER.info("后台维护已启动：在线状态核对与令牌清理（归档已按配置关闭）");
        }
    }

    /**
     * 停止后台任务。
     */
    public void stop() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(2, TimeUnit.SECONDS)) scheduler.shutdownNow();
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        LOGGER.info("后台维护已停止");
    }

    /**
     * 清理过期登录令牌。
     */
    private void sweepTokens() {
        try {
            int removed = userTokenDao.deleteExpired();
            if (removed > 0) {
                LOGGER.info("已清理过期登录令牌 " + removed + " 条");
            }
        } catch (RuntimeException e) {
            LOGGER.warning("清理过期令牌任务异常");
        }
    }

    /**
     * 归档陈年已读消息。
     */
    private void archiveMessages() {
        int keepDays = Math.max(1, ProjectConfig.getInt("chat.maintenance.archiveAfterDays", 30));
        int batch = Math.max(1, ProjectConfig.getInt("chat.maintenance.archiveBatchLimit", 500));
        LocalDateTime threshold = LocalDateTime.now().minusDays(keepDays);
        try {
            long start = System.nanoTime();
            int archived = messageDao.archiveReadMessages(threshold, batch);
            LOGGER.info("ARCHIVE moved=" + archived + " keepDays=" + keepDays
                    + " millis=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        } catch (RuntimeException e) {
            LOGGER.warning("ARCHIVE failed=1");
        }
    }

    /**
     * 守护线程工厂：维护线程不应阻止 JVM 退出。
     */
    private static final class MaintenanceThreadFactory implements ThreadFactory {

        private final AtomicInteger counter = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "maintenance-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    }
}
