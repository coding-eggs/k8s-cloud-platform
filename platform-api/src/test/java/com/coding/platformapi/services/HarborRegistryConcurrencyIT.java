package com.coding.platformapi.services;

import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.system.PlatformCredentialMapper;
import com.coding.data.mapper.system.PlatformRegistryProjectMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.system.PlatformCredential;
import com.coding.data.models.system.PlatformRegistryProject;
import com.coding.common.lock.DistributedLockConfiguration;
import com.coding.common.lock.DistributedLockExecutor;
import com.coding.platformapi.credential.CredentialSecret;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.registry.HarborAdminClient;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.coding.platformapi.registry.HarborProjectLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.redisson.api.RedissonClient;
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Two API service instances with independent Redisson clients. Start a private Redis on a random
 * loopback port. Use -Dtest=HarborRegistryConcurrencyIT and optionally -Dredis.test.executable=...
 */
class HarborRegistryConcurrencyIT {
    private static final String CLUSTER = "cluster-a";
    private static final String HOST = "harbor.example.test";
    private static final String TENANT = "alpha";
    private static final String PROJECT = "t-alpha";
    private static final HarborAdminClient.HarborRobot ROBOT =
            new HarborAdminClient.HarborRobot(7L, "robot-account", "test-secret");

    @TempDir
    static Path redisDir;
    private static Process server;
    private static int port;
    private static final String REDIS_PASSWORD = UUID.randomUUID().toString();
    private static RedissonClient firstClient;
    private static RedissonClient secondClient;

    /** 在回环地址启动独立 Redis，供两个服务实例通过不同客户端竞争项目锁。 */
    @BeforeAll
    static void startRedis() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (ServerSocket socket = new ServerSocket(0, 1, loopback)) {
            port = socket.getLocalPort();
        }
        Path configPath = redisDir.resolve("redis.conf");
        Files.writeString(configPath, "bind 127.0.0.1\nport " + port + "\nrequirepass " + REDIS_PASSWORD
                + "\nsave \"\"\nappendonly no\n");
        server = new ProcessBuilder(System.getProperty("redis.test.executable", "redis-server"), configPath.toString())
                .directory(redisDir.toFile()).redirectErrorStream(true)
                .redirectOutput(redisDir.resolve("redis.log").toFile()).start();
        long deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (true) {
            try (Socket ignored = new Socket(loopback, port)) {
                break;
            } catch (IOException e) {
                if (!server.isAlive() || System.nanoTime() >= deadline) {
                    throw new IOException("Test Redis startup failed: " + Files.readString(redisDir.resolve("redis.log")), e);
                }
                Thread.sleep(50);
            }
        }
        DataRedisConnectionDetails redis = mock(DataRedisConnectionDetails.class);
        when(redis.getStandalone()).thenReturn(DataRedisConnectionDetails.Standalone.of("127.0.0.1", port, 2));
        when(redis.getPassword()).thenReturn(REDIS_PASSWORD);
        DistributedLockConfiguration config = new DistributedLockConfiguration();
        firstClient = config.redissonClient(redis, new DataRedisProperties());
        secondClient = config.redissonClient(redis, new DataRedisProperties());
    }

    @AfterAll
    static void stopRedis() throws Exception {
        try {
            if (firstClient != null) {
                firstClient.shutdown(0, 2, SECONDS);
            }
            if (secondClient != null) {
                secondClient.shutdown(0, 2, SECONDS);
            }
        } finally {
            if (server != null && server.isAlive()) {
                // Allow Redis to close its own server and background I/O resources on Windows.
                try (Socket socket = new Socket("127.0.0.1", port)) {
                    socket.getOutputStream().write(("AUTH " + REDIS_PASSWORD + "\r\nSHUTDOWN NOSAVE\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    assertThat(server.waitFor(10, SECONDS)).as("temporary Redis shut down").isTrue();
                } finally {
                    if (server.isAlive()) {
                        server.destroyForcibly().waitFor(5, SECONDS);
                    }
                }
            }
        }
    }

    private final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    private final PlatformRegistryProjectMapper projects = mock(PlatformRegistryProjectMapper.class);
    private final PlatformCredentialMapper credentials = mock(PlatformCredentialMapper.class);
    private final CredentialService credentialService = mock(CredentialService.class);
    private final K8sComponentClient components = mock(K8sComponentClient.class);
    private final HarborInstallLocator installs = mock(HarborInstallLocator.class);
    private final HarborAdminClient harbor = mock(HarborAdminClient.class);

    private HarborRegistryService first;
    private HarborRegistryService second;
    private HarborProjectLock secondLock;

    @BeforeEach
    void createReplicas() {
        first = service(new HarborProjectLock(new DistributedLockExecutor(firstClient)));
        secondLock = spy(new HarborProjectLock(new DistributedLockExecutor(secondClient)));
        second = service(secondLock);
        when(installs.access(CLUSTER)).thenReturn(new HarborInstallLocator.Access(HOST, false));
        when(components.harborAdminPassword(anyString(), anyString(), anyString())).thenReturn("test-password");
        when(harbor.createRobot(anyString(), anyString(), anyString(), anyString())).thenReturn(ROBOT);
        when(credentialService.upsertManagedRegistry(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString())).thenReturn("credential");
        registerTenant(TENANT);
    }

    private HarborRegistryService service(HarborProjectLock lock) {
        return new HarborRegistryService(tenants, projects, credentials, credentialService, components,
                mock(K8sProvisioningService.class), installs, harbor, mock(RegistryPullSecretService.class), lock);
    }

    private PlatformTenant registerTenant(String name) {
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId(name);
        tenant.setName(name);
        tenant.setServiceAccount(name);
        tenant.setStatus((byte) 1);
        when(tenants.selectByPrimaryKey(name)).thenReturn(tenant);
        return tenant;
    }

    @Test
    void harborUsesItsExistingRedisKeyAndLeavesOtherFeaturesIndependent() {
        DistributedLockExecutor locks = new DistributedLockExecutor(secondClient);
        HarborProjectLock harborLock = new HarborProjectLock(new DistributedLockExecutor(firstClient));
        String oldKey = "platform:lock:harbor-project:" + CLUSTER + ":" + PROJECT;
        harborLock.withLock(CLUSTER, PROJECT, () -> {
            assertThat(secondClient.getLock(oldKey).tryLock()).as("原项目键在另一副本已被占用").isFalse();
            String otherResource = "example:" + CLUSTER + ":" + PROJECT;
            String result = locks.withLock(otherResource, Duration.ZERO, () -> "completed");
            assertThat(result).isEqualTo("completed");
            return null;
        });
        assertThat(secondClient.getLock(oldKey).isLocked()).isFalse();
    }

    /** 将手工重建与全量同步安排到同一项目，检查后到的操作是否复用已更新的机器人账号。 */
    @Test
    void fullSyncWaitsForManualRebuildOfSameProjectAndReusesNewRobot() throws Exception {
        // Both replicas see the same committed project and credential, as they would with shared MySQL.
        AtomicReference<PlatformRegistryProject> saved = new AtomicReference<PlatformRegistryProject>();
        when(projects.selectByClusterAndTenant(CLUSTER, TENANT)).thenAnswer(call -> saved.get());
        when(projects.insert(any())).thenAnswer(call -> {
            PlatformRegistryProject row = call.getArgument(0);
            if (TENANT.equals(row.getTenantId())) {
                saved.set(row);
            }
            return 1;
        });
        PlatformCredential usable = new PlatformCredential();
        usable.setEnabled(1);
        usable.setSecretEncrypted("test-ciphertext");
        usable.setEndpoint("http://" + HOST);
        when(credentials.selectById("credential")).thenReturn(usable);
        when(credentialService.resolveSecret("credential")).thenReturn(new CredentialSecret(ROBOT.name(), ROBOT.secret()));
        PlatformTenant tenant = tenants.selectByPrimaryKey(TENANT);
        when(tenants.listAll()).thenReturn(List.of(tenant));

        CountDownLatch attempted = new CountDownLatch(1);
        doAnswer(invocation -> {
            attempted.countDown();
            return invocation.callRealMethod();
        }).when(secondLock).withLock(eq(CLUSTER), eq(PROJECT), any());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = blockRobotCreation(entered);
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-HarborRegistryConcurrencyIT-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<HarborRegistryService.SyncItem> rebuild = pool.submit(() -> first.rebuild(CLUSTER, TENANT));
            try {
                assertThat(entered.await(10, SECONDS)).isTrue();
                Future<HarborRegistryService.SyncResult> sync = pool.submit(() -> second.ensureAll(CLUSTER));
                assertThat(attempted.await(10, SECONDS)).as("a full sync reached the same project lock").isTrue();
                assertThatThrownBy(() -> sync.get(300, MILLISECONDS)).isInstanceOf(TimeoutException.class);
                release.countDown();
                assertThat(rebuild.get(10, SECONDS).status()).isEqualTo("READY");
                assertThat(sync.get(10, SECONDS).failed()).isZero();
                verify(harbor).createRobot(anyString(), anyString(), anyString(), eq(PROJECT));
            } finally {
                release.countDown();
            }
        }
    }

    /** 改变集群或租户以构造不同项目，检查首个项目阻塞时另一项目能否完成。 */
    @ParameterizedTest
    @CsvSource({"cluster-a,beta", "cluster-b,alpha"})
    void independentProjectCanFinishWhileFirstRobotIsBeingCreated(String otherCluster, String otherTenant)
            throws Exception {
        when(installs.access("cluster-b")).thenReturn(new HarborInstallLocator.Access("harbor-b.example.test", false));
        registerTenant("beta");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = blockRobotCreation(entered);
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-HarborRegistryConcurrencyIT-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<HarborRegistryService.SyncItem> alpha = pool.submit(() -> first.rebuild(CLUSTER, TENANT));
            try {
                assertThat(entered.await(10, SECONDS)).isTrue();
                Future<HarborRegistryService.SyncItem> independent =
                        pool.submit(() -> second.rebuild(otherCluster, otherTenant));
                assertThat(independent.get(5, SECONDS).status()).isEqualTo("READY");
            } finally {
                release.countDown();
            }
            assertThat(alpha.get(10, SECONDS).status()).isEqualTo("READY");
        }
    }

    private CountDownLatch blockRobotCreation(CountDownLatch entered) {
        CountDownLatch release = new CountDownLatch(1);
        when(harbor.createRobot(eq("http://" + HOST), anyString(), anyString(), eq(PROJECT))).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(15, SECONDS)).as("release first robot creation").isTrue();
            return ROBOT;
        });
        return release;
    }

    @Test
    void secondReplicaCanRebuildAfterFirstReplicaThrows() throws Exception {
        // Reading the project ledger fails inside the locked callback, before any Harbor write.
        when(projects.selectByClusterAndTenant(CLUSTER, TENANT))
                .thenThrow(new IllegalStateException("mapper unavailable"))
                .thenReturn(null);
        assertThatThrownBy(() -> first.rebuild(CLUSTER, TENANT)).isInstanceOf(IllegalStateException.class);
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), Thread.ofPlatform().name("test-HarborRegistryConcurrencyIT-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<HarborRegistryService.SyncItem> retry = pool.submit(() -> second.rebuild(CLUSTER, TENANT));
            assertThat(retry.get(5, SECONDS).status()).isEqualTo("READY");
        }
    }
}
