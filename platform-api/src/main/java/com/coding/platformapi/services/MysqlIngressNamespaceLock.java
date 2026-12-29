package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;

/**
 * MySQL 命名锁（GET_LOCK）。锁绑定在一条<b>独占</b>连接上，body 里的 mapper 调用走别的连接（自动提交），
 * 所以 body 内的读看得到其他实例已提交的分配、body 内的释放在放锁前就已提交。
 * 锁名 = {@code ingress:} + sha1(集群/命名空间)，不超过 MySQL 的 64 字符上限。
 */
@Slf4j
@Component
public class MysqlIngressNamespaceLock implements IngressNamespaceLock {

    private static final int TIMEOUT_SECONDS = 30;

    private final DataSource dataSource;

    public MysqlIngressNamespaceLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 在命名空间入口锁的保护范围内执行操作。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @param body 获取锁后在原有事务范围内执行的同步回调
     */
    @Override
    public void run(String clusterId, String namespace, Runnable body) {
        // 以集群和命名空间确定锁名，该空间内不同实例共用同一把网关同步锁。
        String name = lockName(clusterId, namespace);
        boolean completed = false;
        // 获取和释放命名锁使用同一条连接，回调的事务仍由业务方管理。
        try (Connection c = dataSource.getConnection()) {
            if (!acquire(c, name)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "命名空间 " + namespace + " 的网关端口正在被其他发布同步，请稍后重试");
            }
            try {
                body.run();
                completed = true;
            } finally {
                // 回调可能已经提交。仅当回调成功时，释放故障才作为本次操作的主异常。
                release(c, name, completed);
            }
        } catch (SQLException e) {
            String message = completed ? "网关端口同步已执行，关闭锁连接失败，请先核对同步结果"
                    : "获取网关端口同步锁失败";
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, message, e);
        }
    }

    /** 业务回调已失败时只记释放故障，保留原业务异常、业务码和调用方的重试判断。 */
    private static void release(Connection connection, String name, boolean completed) {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, name);
            statement.execute();
        } catch (SQLException | RuntimeException failure) {
            if (completed) {
                throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                        "网关端口同步已执行，释放同步锁失败，请先核对同步结果", failure);
            }
            log.warn("网关端口同步失败后释放锁异常", FailureDiagnostics.diagnostic(failure));
        } catch (Error releaseError) {
            // 仅在已有业务失败时保护原异常。正常完成后的严重错误仍交给调用方。
            if (completed) {
                throw releaseError;
            }
            log.error("网关端口同步失败后释放锁出错，异常类型={}", releaseError.getClass().getName());
        }
    }

    private static boolean acquire(Connection c, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            ps.setString(1, name);
            ps.setInt(2, TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    static String lockName(String clusterId, String namespace) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1")
                    .digest((clusterId + "/" + namespace).getBytes(StandardCharsets.UTF_8));
            return "ingress:" + HexFormat.of().formatHex(h);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
