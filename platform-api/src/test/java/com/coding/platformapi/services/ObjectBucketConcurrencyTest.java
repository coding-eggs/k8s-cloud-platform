package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.lock.DistributedLockExecutor;
import com.coding.common.models.objectstorage.ObjectBucketDTO;
import com.coding.data.mapper.system.PlatformObjectBucketMapper;
import com.coding.data.mapper.system.PlatformObjectCredentialMapper;
import com.coding.data.mapper.system.PlatformObjectQuotaMapper;
import com.coding.data.models.system.PlatformObjectBucket;
import com.coding.platformapi.configs.ObjectStorageProperties;
import com.coding.platformapi.k8s.K8sObjectStorageClient;
import com.coding.platformapi.models.ObjectStorageCreateBucket;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 两个 API 实例共享额度、台账和远端桶。用信号控制并发交错，避免依赖调度速度。 */
class ObjectBucketConcurrencyTest {
    private final PlatformObjectBucketMapper buckets = mock(PlatformObjectBucketMapper.class);
    private final K8sObjectStorageClient s3 = mock(K8sObjectStorageClient.class);
    private final Map<String, ReentrantLock> mutexes = new ConcurrentHashMap<>();
    private final Set<String> remote = ConcurrentHashMap.newKeySet();
    private final Map<String, PlatformObjectBucket> ledger = new ConcurrentHashMap<>();
    private final CountDownLatch firstEntered = new CountDownLatch(1);
    private final CountDownLatch competing = new CountDownLatch(1);

    /** 两个不同桶争用最后一个名额。第二个请求取得锁后必须重读已用数量。 */
    @Test
    void twoServicesCannotConsumeTheLastSlotTwice() throws Exception {
        ObjectStorageService first = service();
        ObjectStorageService second = service();
        when(buckets.countActiveByTenant("c", "tenant")).thenAnswer(call -> ledger.size());
        when(buckets.insert(any())).thenAnswer(call -> record(call.getArgument(0)));
        when(s3.createBucket(anyString(), anyString(), anyString())).thenAnswer(call -> {
            String bucket = call.getArgument(2);
            if (bucket.endsWith("-one")) {
                awaitCompetitor();
            } else {
                competing.countDown();
            }
            return remote.add(bucket);
        });

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> one = workers.submit(() -> first.createBucket(request("one", null), "a"));
            assertThat(firstEntered.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> two = workers.submit(() -> second.createBucket(request("two", null), "b"));
            one.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> two.get(10, TimeUnit.SECONDS)).hasRootCauseInstanceOf(CloudPlatformException.class)
                    .hasMessageContaining("上限");
        }
        assertThat(remote).containsExactly(ObjectStorageService.bucketName("tenant", "one"));
        assertThat(ledger.keySet()).containsExactlyElementsOf(remote);
        verify(s3, times(1)).createBucket(anyString(), anyString(), anyString());
    }

    /** 首个请求已核对台账，即将补偿删除。同名重试不能先接管该桶再遭旧请求删除。 */
    @Test
    void compensationFinishesBeforeSameNameCanBeRegistered() throws Exception {
        ObjectStorageService first = service();
        ObjectStorageService second = service();
        String bucket = ObjectStorageService.bucketName("tenant", "one");
        when(s3.createBucket(anyString(), anyString(), anyString())).thenAnswer(call -> remote.add(bucket));
        when(s3.listBuckets(anyString(), anyString())).thenReturn(List.of(new ObjectBucketDTO(bucket, "2026-01-01T00:00Z")));
        when(buckets.selectActiveByBucket("c", bucket)).thenAnswer(call -> ledger.get(bucket));
        when(buckets.insert(any())).thenAnswer(call -> {
            int inserted = record(call.getArgument(0));
            competing.countDown();
            return inserted;
        });
        doThrow(new IllegalStateException("quota")).when(s3).setBucketQuota(any(), any(), any(), anyLong());
        doAnswer(call -> {
            awaitCompetitor();
            remote.remove(bucket);
            return null;
        }).when(s3).deleteBucket(any(), any(), any());

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> one = workers.submit(() -> first.createBucket(request("one", 100L), "a"));
            assertThat(firstEntered.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> two = workers.submit(() -> second.createBucket(request("one", null), "b"));
            assertThatThrownBy(() -> one.get(10, TimeUnit.SECONDS)).hasMessageContaining("已回滚");
            two.get(10, TimeUnit.SECONDS);
        }
        assertThat(ledger).containsOnlyKeys(bucket);
        assertThat(remote).containsExactly(bucket);
    }

    private int record(PlatformObjectBucket row) {
        ledger.put(row.getBucket(), row);
        return 1;
    }

    private void awaitCompetitor() throws InterruptedException {
        firstEntered.countDown();
        assertThat(competing.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private static ObjectStorageCreateBucket request(String name, Long quota) {
        return new ObjectStorageCreateBucket("c", "tenant", name, null, quota);
    }

    private ObjectStorageService service() {
        ObjectStorageProperties properties = new ObjectStorageProperties();
        properties.setDefaultMaxBuckets(1);
        return new ObjectStorageService(buckets, mock(PlatformObjectCredentialMapper.class),
                mock(PlatformObjectQuotaMapper.class), s3, mock(ClusterComponentService.class),
                mock(ClusterService.class), properties, locks());
    }

    /** 模拟两个独立 Redisson 客户端，只共享同名锁。 */
    private DistributedLockExecutor locks() {
        RedissonClient redis = mock(RedissonClient.class);
        when(redis.getLock(anyString())).thenAnswer(call -> {
            ReentrantLock mutex = mutexes.computeIfAbsent(call.getArgument(0), key -> new ReentrantLock());
            RLock lock = mock(RLock.class);
            when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenAnswer(attempt -> {
                if (mutex.isLocked() && !mutex.isHeldByCurrentThread()) {
                    competing.countDown();
                }
                return mutex.tryLock(10, TimeUnit.SECONDS);
            });
            when(lock.isHeldByCurrentThread()).thenAnswer(check -> mutex.isHeldByCurrentThread());
            doAnswer(unlock -> {
                mutex.unlock();
                return null;
            }).when(lock).unlock();
            return lock;
        });
        return new DistributedLockExecutor(redis);
    }
}
