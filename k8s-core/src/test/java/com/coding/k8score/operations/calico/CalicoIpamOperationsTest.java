package com.coding.k8score.operations.calico;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.IpamBlockStatDTO;
import com.coding.common.models.k8s.dto.IpamIpDetailDTO;
import com.coding.common.models.k8s.dto.PoolIpamSummaryDTO;
import com.coding.k8score.converter.impl.calico.IppoolConverter;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigInteger;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * CalicoIpamOperations 单测。
 * <p>覆盖两层：
 * <ol>
 *   <li><b>parseBlock（真实 CRD 形态）</b>——{@code unallocated} 是块内「空闲偏移」整数列表、
 *       {@code allocations} 位图兜底；这是历史 bug（把偏移当 IP 字符串解析 → 全块误判已分配）的回归防线。</li>
 *   <li><b>纯计算</b>（summarize/blockStats/isFree/nextFreeBlocks/blockIps，脱离 client）——
 *       铁律用例：/8 池 + 3 个已物化块瞬时返回，证明空闲靠「缺席」判定、永不枚举补集 T。</li>
 * </ol>
 * <p>建模口径：<b>Calico 用满整块</b>（偏移 0..2^N−1，含传统 network/broadcast），故 /26 块 totalIps=64。
 */
class CalicoIpamOperationsTest {

    private final CalicoIpamOperations ops = new CalicoIpamOperations(mock(KubernetesClient.class), new IppoolConverter());

    // ---------- 测试辅助 ----------

    private static BigInteger bi(String ip) throws Exception {
        return new BigInteger(1, InetAddress.getByName(ip).getAddress());
    }

    private static CalicoIpamOperations.IpRange range(String start, String end) throws Exception {
        return new CalicoIpamOperations.IpRange(bi(start), bi(end));
    }

    /** 从块网络基址起连续 count 个偏移的空闲集（绝对 IP）。 */
    private static Set<BigInteger> v4FreeRange(String netStartIp, int count) throws Exception {
        BigInteger b = bi(netStartIp);
        Set<BigInteger> s = new HashSet<>(count);
        for (int i = 0; i < count; i++) {
            s.add(b.add(BigInteger.valueOf(i)));
        }
        return s;
    }

    private static CalicoIpamOperations.BlockInfo block(String cidr, Set<BigInteger> free, String node) {
        return new CalicoIpamOperations.BlockInfo(cidr, free, node, false);
    }

    /** 造一个 spec 形态的 GenericKubernetesResource（走 parseBlock 真实入口）。 */
    private static GenericKubernetesResource blockRes(Map<String, Object> spec) {
        GenericKubernetesResource res = new GenericKubernetesResource();
        Map<String, Object> props = new HashMap<>();
        props.put("spec", spec);
        res.setAdditionalProperties(props);
        return res;
    }

    // ---------- parseBlock：真实 Calico CRD 形态（bug 回归防线） ----------

    @Test
    void parseBlock_interprets_unallocated_as_integer_offsets() throws Exception {
        // 真实 IPAMBlock：unallocated = 块内「空闲偏移」整数列表（非 IP 字符串）。offsets 0/1/2 → .0/.1/.2 free。
        GenericKubernetesResource res = blockRes(Map.of(
                "cidr", "10.48.3.0/26",
                "unallocated", List.of(0, 1, 2),
                "affinity", "host:node-7",
                "deleted", false
        ));
        CalicoIpamOperations.BlockInfo b = ops.parseBlock(res);
        assertThat(b).isNotNull();
        assertThat(b.cidr()).isEqualTo("10.48.3.0/26");
        assertThat(b.node()).isEqualTo("node-7");
        assertThat(b.deleted()).isFalse();
        // 空闲集 = 基址 + offset（绝对 IP），而非把 "0"/"1"/"2" 当 IP 解析
        assertThat(b.unallocated()).containsExactlyInAnyOrder(
                bi("10.48.3.0"), bi("10.48.3.1"), bi("10.48.3.2"));
    }

    @Test
    void parseBlock_falls_back_to_allocations_bitmap() throws Exception {
        // unallocated 缺席 → allocations 位图（index=偏移，null=空闲、非 null=已分配）
        List<Object> allocs = new ArrayList<>();
        allocs.add(null); // offset 0 free
        allocs.add(0);    // offset 1 allocated（attr idx 0）
        allocs.add(null); // offset 2 free
        GenericKubernetesResource res = blockRes(Map.of(
                "cidr", "10.48.3.0/26",
                "allocations", allocs,
                "affinity", "host:node-9"
        ));
        CalicoIpamOperations.BlockInfo b = ops.parseBlock(res);
        assertThat(b.unallocated()).containsExactlyInAnyOrder(
                bi("10.48.3.0"), bi("10.48.3.2"));
    }

    @Test
    void parseBlock_fully_allocated_block_has_empty_free_set() {
        // unallocated = []（全满）→ 空闲集为空（正确语义；旧 bug 的空集是「解析失败」，成因不同但形态相同）
        GenericKubernetesResource res = blockRes(Map.of(
                "cidr", "10.48.3.0/26",
                "unallocated", List.of(),
                "deleted", false
        ));
        CalicoIpamOperations.BlockInfo b = ops.parseBlock(res);
        assertThat(b).isNotNull();
        assertThat(b.unallocated()).isEmpty();
    }

    // ---------- 铁律：大池不枚举补集 ----------

    @Test
    void summarize_big_pool_few_blocks_no_complement_enumeration() throws Exception {
        // /8 池 = 2^24 地址（Calico 用满整块）；仅 3 个已物化 /26 块。若枚举补集会迭代 ~1600 万，必然慢/OOM。
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(
                block("10.0.0.0/26", v4FreeRange("10.0.0.0", 64), "n1"),   // 空块：free=64, allocated=0
                block("10.0.0.64/26", v4FreeRange("10.0.0.64", 30), "n2"), // free=30, allocated=34
                block("10.0.1.0/26", Set.of(), "n3")                        // 满块：free=0, allocated=64
        );

        long t0 = System.nanoTime();
        PoolIpamSummaryDTO s = ops.summarize("big-pool", "10.0.0.0/8", 26, blocks, List.of());
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertThat(s.getCapacity()).isEqualTo(16_777_216L);      // 2^24（用满整块）
        assertThat(s.getBlockCount()).isEqualTo(3);
        assertThat(s.getAllocated()).isEqualTo(98L);             // 0 + 34 + 64
        assertThat(s.getReserved()).isZero();
        assertThat(s.getFree()).isEqualTo(16_777_216L - 98L);    // 含全部未物化块空间
        // 不枚举补集 → 毫秒级返回（留足余量，避免 CI 抖动误报）
        assertThat(ms).isLessThan(2000);
    }

    @Test
    void summarize_ipv6_pool_capacity_saturates_no_overflow() {
        // /64 IPv6 池容量 = 2^64 > Long.MAX_VALUE → capacity 饱和封顶，不溢出；free 仍正确（allocated 来自已物化块）
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(
                block("fd00::/122", Set.of(), "n1") // /122 = 64 地址，满块 → allocated=64
        );
        PoolIpamSummaryDTO s = ops.summarize("v6", "fd00::/64", 122, blocks, List.of());
        assertThat(s.getCapacity()).isEqualTo(Long.MAX_VALUE);   // 饱和
        assertThat(s.getBlockCount()).isEqualTo(1);
        assertThat(s.getAllocated()).isEqualTo(64L);
        // free = capacity − allocated（饱和后仍非负）
        assertThat(s.getFree()).isGreaterThanOrEqualTo(0);
    }

    /** 后加的保留段覆盖末两个地址，已分配地址释放后才转为保留。池、块和地址明细应一致。 */
    @ParameterizedTest
    @CsvSource({"62, 2, 0", "63, 1, 1", "64, 0, 2"})
    void allocationTakesPriorityOverReservation(int unused, long allocated, long reserved) throws Exception {
        String cidr = "10.2.0.0/26";
        CalicoIpamOperations.BlockInfo block = block(cidr, v4FreeRange("10.2.0.0", unused), "n1");
        List<CalicoIpamOperations.IpRange> ranges = List.of(range("10.2.0.62", "10.2.0.63"));

        PoolIpamSummaryDTO pool = ops.summarize("p", cidr, 26, List.of(block), ranges);
        IpamBlockStatDTO stat = ops.blockStats(List.of(block), cidr, null, ranges).getFirst();
        List<IpamIpDetailDTO> ips = ops.blockIps(cidr, block, ranges, Map.of());

        assertThat(pool.getAllocated()).isEqualTo(allocated);
        assertThat(pool.getFree()).isEqualTo(62L);
        assertThat(pool.getReserved()).isEqualTo(reserved);
        assertThat(stat.getAllocated()).isEqualTo(allocated);
        assertThat(stat.getFree()).isEqualTo(62L);
        assertThat(stat.getReserved()).isEqualTo(reserved);
        assertThat(ips).filteredOn(ip -> "allocated".equals(ip.getStatus())).hasSize((int) allocated);
        assertThat(ips).filteredOn(ip -> "reserved".equals(ip.getStatus())).hasSize((int) reserved);
        assertThat(ips).filteredOn(ip -> "free".equals(ip.getStatus())).hasSize(62);
    }

    /** 缺少未分配集合时，池汇总仍按没有已知空位处理，整块保留也不能冲掉删除守卫依赖的占用数。 */
    @Test
    void missingUnusedSlotsCannotClearAllocatedCount() throws Exception {
        CalicoIpamOperations.BlockInfo full = block("10.2.0.0/26", null, "n1");
        List<CalicoIpamOperations.IpRange> ranges = List.of(range("10.2.0.0", "10.2.0.63"));

        PoolIpamSummaryDTO pool = ops.summarize("p", full.cidr(), 26, List.of(full), ranges);

        assertThat(pool.getAllocated()).isEqualTo(64L);
        assertThat(pool.getReserved()).isZero();
        assertThat(pool.getFree()).isZero();
    }

    /** 保留段跨越两个在用块、已删除块和未创建空间，重叠段只计一次，越界偏移和池外地址不参与。 */
    @Test
    void summaryClipsReservationsAndSubtractsOnlyLiveAllocations() throws Exception {
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(
                block("10.3.1.64/26", Set.of(bi("10.3.1.64"), bi("10.3.1.65"), bi("10.3.1.128")), "n2"),
                new CalicoIpamOperations.BlockInfo("10.3.1.128/26", Set.of(), "old", true),
                block("10.3.1.0/26", v4FreeRange("10.3.1.0", 62), "n1"),
                block("10.3.2.0/26", Set.of(), "other"));
        List<CalicoIpamOperations.IpRange> ranges = List.of(range("10.3.1.126", "10.3.1.130"),
                range("10.3.1.62", "10.3.1.65"), range("10.3.1.60", "10.3.1.67"),
                range("10.3.1.254", "10.3.2.3"));

        PoolIpamSummaryDTO pool = ops.summarize("p", "10.3.1.0/24", 26, blocks, ranges);

        assertThat(pool.getBlockCount()).isEqualTo(2);
        assertThat(pool.getAllocated()).isEqualTo(64L);
        // 两个在用块各保留 2 个地址，已删除块和未创建空间仍有 3 + 2 个保留地址。
        assertThat(pool.getReserved()).isEqualTo(9L);
        assertThat(pool.getFree()).isEqualTo(183L);
    }

    /** IPv6 池和保留区间都超出 long 容量，先排除已分配地址再统计，末尾唯一空闲地址不能被截断。 */
    @Test
    void largeIpv6PoolCountsTheUnreservedTailWithoutWalkingThePool() throws Exception {
        CalicoIpamOperations.BlockInfo first = block("fd00::/122", Set.of(bi("fd00::1")), "n1");
        List<CalicoIpamOperations.IpRange> ranges = List.of(range("fd00::", "fd00::ffff:ffff:ffff:fffe"));

        PoolIpamSummaryDTO pool = ops.summarize("v6", "fd00::/64", 122, List.of(first), ranges);

        assertThat(pool.getCapacity()).isEqualTo(Long.MAX_VALUE);
        assertThat(pool.getAllocated()).isEqualTo(63L);
        assertThat(pool.getReserved()).isEqualTo(Long.MAX_VALUE);
        assertThat(pool.getFree()).isOne();
    }

    /** 两段各覆盖 2^62 个 IPv6 地址，扣除其中已分配的 64 个后，保留数可用 long 精确表示。 */
    @Test
    void disjointIpv6ReservationsAreCountedBeforeSaturation() throws Exception {
        List<CalicoIpamOperations.IpRange> ranges = List.of(
                range("fd00::", "fd00::3fff:ffff:ffff:ffff"),
                range("fd00::8000:0:0:0", "fd00::bfff:ffff:ffff:ffff"));
        CalicoIpamOperations.BlockInfo full = block("fd00::/122", Set.of(), "n1");

        PoolIpamSummaryDTO pool = ops.summarize("v6", "fd00::/64", 122, List.of(full), ranges);

        assertThat(pool.getAllocated()).isEqualTo(64L);
        assertThat(pool.getReserved()).isEqualTo(Long.MAX_VALUE - 63L);
        assertThat(pool.getFree()).isEqualTo(Long.MAX_VALUE);
    }

    // ---------- blockStats 三态划分 + reserved ----------

    @Test
    void blockStats_partitions_free_reserved_allocated() throws Exception {
        // 块 10.48.0.0/26：满块 totalIps=64，全 free；保留段 .5–.9（5 个）
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(block("10.48.0.0/26", v4FreeRange("10.48.0.0", 64), "n1"));
        List<CalicoIpamOperations.IpRange> res = List.of(range("10.48.0.5", "10.48.0.9"));

        List<IpamBlockStatDTO> stats = ops.blockStats(blocks, "10.48.0.0/16", null, res);
        assertThat(stats).hasSize(1);
        IpamBlockStatDTO st = stats.get(0);
        assertThat(st.getTotalIps()).isEqualTo(64L);
        assertThat(st.getReserved()).isEqualTo(5L);   // .5–.9 空闲且被保留
        assertThat(st.getFree()).isEqualTo(59L);      // 64 − 5
        assertThat(st.getAllocated()).isZero();
        assertThat(st.getNode()).isEqualTo("n1");
    }

    @Test
    void blockStats_pool_filter_excludes_foreign_blocks() throws Exception {
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(
                block("10.48.0.0/26", v4FreeRange("10.48.0.0", 64), null),
                block("192.168.0.0/26", v4FreeRange("192.168.0.0", 64), null) // 不属于 10.48/16
        );
        List<IpamBlockStatDTO> stats = ops.blockStats(blocks, "10.48.0.0/16", null, List.of());
        assertThat(stats).hasSize(1);
        assertThat(stats.get(0).getCidr()).isEqualTo("10.48.0.0/26");
    }

    // ---------- isFree 点查 ----------

    @Test
    void isFree_single_ip_free_allocated_reserved() throws Exception {
        // 块 offsets 0..60 free（.0–.60），.61/.62/.63 allocated；保留段 .5
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(block("10.48.0.0/26", v4FreeRange("10.48.0.0", 61), null));
        List<CalicoIpamOperations.IpRange> res = List.of(range("10.48.0.5", "10.48.0.5"));

        assertThat(ops.isFree("10.48.0.10", blocks, res)).isTrue();   // 空闲
        assertThat(ops.isFree("10.48.0.61", blocks, res)).isFalse();  // 已分配
        assertThat(ops.isFree("10.48.0.5", blocks, res)).isFalse();   // 被保留
    }

    @Test
    void isFree_unmaterialized_block_is_free() throws Exception {
        // 该块未物化（不在 claimed 集）且无保留 → 整块 free（缺席判定）
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(block("10.48.0.0/26", v4FreeRange("10.48.0.0", 64), null));
        assertThat(ops.isFree("10.48.9.0/26", blocks, List.of())).isTrue();
    }

    // ---------- nextFreeBlocks：跳过已认领，分页 ----------

    @Test
    void nextFreeBlocks_skips_claimed_and_paginates() throws Exception {
        // 池 10.48.0.0/16，blockSize 26（块步长 64）。前两个块位（.0/.64）已认领。
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(
                block("10.48.0.0/26", v4FreeRange("10.0.0.0", 64), null),
                block("10.48.0.64/26", v4FreeRange("10.48.0.64", 64), null)
        );

        List<String> page0 = ops.nextFreeBlocks("10.48.0.0/16", 26, blocks, 0, 3);
        assertThat(page0).containsExactly("10.48.0.128/26", "10.48.0.192/26", "10.48.1.0/26");

        List<String> page1 = ops.nextFreeBlocks("10.48.0.0/16", 26, blocks, 1, 2);
        assertThat(page1).containsExactly("10.48.0.192/26", "10.48.1.0/26");
    }

    // ---------- blockIps：已物化 / 未物化合成 free / allocated 反查 pod ----------

    @Test
    void blockIps_materialized_marks_free_reserved_allocated() throws Exception {
        // 块 offsets 0..62 free（.0–.62），.63 allocated；保留段 .5–.7；pod 占用 .63
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(block("10.48.0.0/26", v4FreeRange("10.48.0.0", 63), "n1"));
        CalicoIpamOperations.BlockInfo b = blocks.get(0);
        List<CalicoIpamOperations.IpRange> res = List.of(range("10.48.0.5", "10.48.0.7"));
        Map<String, CalicoIpamOperations.PodRef> pods = new HashMap<>();
        pods.put("10.48.0.63", new CalicoIpamOperations.PodRef("pod-x", "ns-y", "n1"));

        List<IpamIpDetailDTO> ips = ops.blockIps("10.48.0.0/26", b, res, pods);
        assertThat(ips).hasSize(64); // 满块
        Map<String, String> byIp = new HashMap<>();
        for (IpamIpDetailDTO d : ips) {
            byIp.put(d.getIp(), d.getStatus());
        }
        assertThat(byIp.get("10.48.0.5")).isEqualTo("reserved");
        assertThat(byIp.get("10.48.0.7")).isEqualTo("reserved");
        assertThat(byIp.get("10.48.0.8")).isEqualTo("free");
        assertThat(byIp.get("10.48.0.63")).isEqualTo("allocated");

        IpamIpDetailDTO alloc = ips.stream().filter(d -> d.getIp().equals("10.48.0.63")).findFirst().orElseThrow();
        assertThat(alloc.getPodName()).isEqualTo("pod-x");
        assertThat(alloc.getPodNamespace()).isEqualTo("ns-y");
        assertThat(alloc.getNode()).isEqualTo("n1");
    }

    @Test
    void blockIps_unmaterialized_synthesizes_all_free() throws Exception {
        // 未物化块（block=null）→ 合成全 free（无 allocated/pod），保留段仍标 reserved
        List<CalicoIpamOperations.IpRange> res = List.of(range("10.48.9.3", "10.48.9.4"));
        List<IpamIpDetailDTO> ips = ops.blockIps("10.48.9.0/26", null, res, Map.of());
        assertThat(ips).hasSize(64); // 满块
        long free = ips.stream().filter(d -> d.getStatus().equals("free")).count();
        long reserved = ips.stream().filter(d -> d.getStatus().equals("reserved")).count();
        long allocated = ips.stream().filter(d -> d.getStatus().equals("allocated")).count();
        assertThat(free).isEqualTo(62);   // 64 − 2
        assertThat(reserved).isEqualTo(2);
        assertThat(allocated).isZero();
    }


    /** 枚举上限内仅未分配的地址可以保留，重叠区间只算一次。 */
    @Test
    void blockStatsAtEnumerationLimitHonorsOwnershipAndFilters() throws Exception {
        List<CalicoIpamOperations.BlockInfo> blocks = List.of(
                new CalicoIpamOperations.BlockInfo("10.1.0.0/20", Set.of(), "node-a", true),
                block("10.1.16.0/20", v4FreeRange("10.1.16.0", 4), "Node-A"),
                block("10.1.32.0/20", Set.of(), null));
        List<CalicoIpamOperations.IpRange> reserved = List.of(
                range("10.1.16.1", "10.1.16.2"), range("10.1.16.2", "10.1.16.5"));

        List<IpamBlockStatDTO> stats = ops.blockStats(blocks, "10.1.0.0/16", " NODE-a ", reserved);

        assertThat(stats).singleElement().satisfies(stat -> {
            assertThat(stat.getCidr()).isEqualTo("10.1.16.0/20");
            assertThat(stat.getFree()).isOne();
            assertThat(stat.getReserved()).isEqualTo(3L);
            assertThat(stat.getAllocated()).isEqualTo(4092L);
        });
        assertThat(ops.blockStats(blocks, null, "32.0/", reserved))
                .extracting(IpamBlockStatDTO::getCidr).containsExactly("10.1.32.0/20");
    }

    /** 构造超过明细上限的块，首地址只能计入保留，仍禁止逐 IP 展开。 */
    @Test
    void oversizedBlockDoesNotDeductReservedFreeSlotTwice() throws Exception {
        String cidr = "10.2.0.0/19";
        CalicoIpamOperations.BlockInfo large = block(cidr, v4FreeRange("10.2.0.0", 8192), "n1");
        List<CalicoIpamOperations.IpRange> ranges = List.of(range("10.2.0.0", "10.2.0.0"));

        IpamBlockStatDTO stat = ops.blockStats(List.of(large), null, null, ranges).getFirst();

        assertThat(stat.getTotalIps()).isEqualTo(8192L);
        assertThat(stat.getAllocated()).isZero();
        assertThat(stat.getFree()).isEqualTo(8191L);
        assertThat(stat.getReserved()).isOne();
        assertThatThrownBy(() -> ops.blockIps(cidr, large, ranges, Map.of()))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("4096");
    }

    /** IPv6 枚举上限及超大稀疏块都只统计块内未分配地址，保留段覆盖已分配地址时仍以分配为准。 */
    @ParameterizedTest
    @CsvSource({"fd00::/116, 4096", "fd00::/96, 4294967296"})
    void sparseIpv6BlocksPartitionSlotsAtAndAboveLimit(String cidr, long total) throws Exception {
        Set<BigInteger> unused = Set.of(bi("fd00::"), bi("fd00::1"), bi("fd00::fff"), bi("fd01::"));
        CalicoIpamOperations.BlockInfo block = block(cidr, unused, "n1");
        List<CalicoIpamOperations.IpRange> ranges = List.of(range("fd00::1", "fd00::3"),
                range("fd00::fff", "fd00::1000"));

        IpamBlockStatDTO stat = ops.blockStats(List.of(block), null, null, ranges).getFirst();
        PoolIpamSummaryDTO pool = ops.summarize("v6", cidr, null, List.of(block), ranges);

        assertThat(stat.getTotalIps()).isEqualTo(total);
        assertThat(stat.getFree()).isOne();
        assertThat(stat.getReserved()).isEqualTo(2L);
        assertThat(stat.getAllocated()).isEqualTo(total - 3);
        assertThat(pool.getAllocated()).isEqualTo(stat.getAllocated());
        assertThat(pool.getFree()).isEqualTo(stat.getFree());
        assertThat(pool.getReserved()).isEqualTo(stat.getReserved());
    }

    /** 超大块中两个保留地址都已分配，范围外的空闲地址不计入当前块。 */
    @Test
    void largeBlockStatsUseBoundedCounts() throws Exception {
        CalicoIpamOperations.BlockInfo large = block("10.2.0.0/19",
                Set.of(bi("10.2.0.0"), bi("10.2.31.255"), bi("10.2.32.0")), null);
        List<CalicoIpamOperations.IpRange> reserved = List.of(range("10.2.31.253", "10.2.31.254"));

        IpamBlockStatDTO stat = ops.blockStats(List.of(large), null, " ", reserved).getFirst();

        assertThat(stat.getTotalIps()).isEqualTo(8192L);
        assertThat(stat.getFree()).isEqualTo(2L);
        assertThat(stat.getReserved()).isZero();
        assertThat(stat.getAllocated()).isEqualTo(8190L);
    }

    /** 有偏移列表时不回退到位图，忽略负数和非数字，重复偏移只计一次。 */
    @Test
    void mixedOffsetsKeepPriorityOverAllocationBitmap() throws Exception {
        GenericKubernetesResource resource = blockRes(Map.of("cidr", "10.2.3.0/26",
                "unallocated", List.of("1", -1, 2, 2L), "allocations", Collections.singletonList(null),
                "deleted", true, "affinity", "virtual:node"));
        CalicoIpamOperations.BlockInfo parsed = ops.parseBlock(resource);
        assertThat(parsed.unallocated()).containsExactly(bi("10.2.3.2"));
        assertThat(parsed.deleted()).isTrue();
        assertThat(parsed.node()).isNull();
    }
}
