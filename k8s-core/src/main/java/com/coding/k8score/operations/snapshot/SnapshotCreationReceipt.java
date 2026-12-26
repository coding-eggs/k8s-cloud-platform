package com.coding.k8score.operations.snapshot;

import com.coding.data.models.k8s.SnapshotRun;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.*;
import io.fabric8.kubernetes.client.dsl.Resource;

import java.util.concurrent.*;
import java.util.function.Predicate;

/** Recovers a lost create response from the first ADDED after a previously committed, empty LIST. */
final class SnapshotCreationReceipt {
    static final String INTENT="platform.coding.com/snapshot-intent";

    static ListOptions exactName(String name) {
        return new ListOptionsBuilder().withFieldSelector("metadata.name="+name).build();
    }

    static String cursor(KubernetesResourceList<? extends HasMetadata> list) {
        if (!list.getItems().isEmpty()) {
            throw uncertain(list.getItems().getFirst(),"预定名称已被占用");
        }
        String rv=list.getMetadata()==null ? null : list.getMetadata().getResourceVersion();
        if (rv==null || rv.isBlank() || "0".equals(rv)) {
            throw new IllegalStateException("未取得创建前的列表版本");
        }
        return rv;
    }

    static String intent(SnapshotRun run,String kind,String name) {
        return SnapshotAutomationOperations.signature(run,"create:"+kind+"/"+name);
    }

    /** 核对快照对象与创建记录之间的身份关系。 */
    static <T extends HasMetadata> String resolve(Resource<T> named,T live,SnapshotRun run,String knownUid,
                                                  String cursor,Predicate<T> template) {
        if (SnapshotAutomationOperations.owned(live,run,knownUid)) {
            return live.getMetadata().getUid();
        }
        if (knownUid!=null || cursor==null || !intentMatches(live,run)) {
            throw uncertain(live,"资源身份不符");
        }
        CompletableFuture<T> first=new CompletableFuture<T>();
        ListOptions options=new ListOptionsBuilder(exactName(live.getMetadata().getName()))
                .withResourceVersion(cursor).withTimeoutSeconds(4L).build();
        try (Watch ignored=named.watch(options,new Watcher<>() {
            @Override
            public void eventReceived(Action action,T obj) {
                if (action==Action.ADDED) {
                    first.complete(obj);
                }
                if (action==Action.ERROR) {
                    first.completeExceptionally(uncertain(live,"创建事件历史不可读"));
                }
            }

            @Override
            public boolean reconnecting() { return false; }

            @Override
            public void onClose(WatcherException e) {
                if (e!=null && e.isHttpGone()) {
                    first.completeExceptionally(uncertain(live,"创建事件历史已过期"));
                }
                else {
                    first.completeExceptionally(new KubernetesClientException("创建事件观察中断",e));
                }
            }
        })) {
            T original=first.get(5,TimeUnit.SECONDS);
            if (!SnapshotAutomationOperations.sameUid(original,live.getMetadata().getUid())
                    || !original.getMetadata().getName().equals(live.getMetadata().getName())
                    || !original.getMetadata().getNamespace().equals(live.getMetadata().getNamespace())
                    || !intentMatches(original,run) || !template.test(original) || !template.test(live)) {
                throw uncertain(live,"首个创建事件与当前 UID 或规格不符");
            }
            return live.getMetadata().getUid();
        } catch (KubernetesClientException e) {
            if (e.getCode()==410) {
                throw uncertain(live,"创建事件历史已过期");
            }
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw new KubernetesClientException("创建事件观察失败",e);
        } catch (TimeoutException e) {
            throw new KubernetesClientException("等待创建事件回放超时",e);
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
            throw new KubernetesClientException("创建事件观察中断",e);
        }
    }

    private static boolean intentMatches(HasMetadata item,SnapshotRun run) {
        return run.getId().equals(item.getMetadata().getLabels().get("platform.coding.com/snapshot-run"))
                && intent(run,item.getKind(),item.getMetadata().getName()).equals(item.getMetadata().getLabels().get(INTENT));
    }

    static SnapshotAutomationOperations.UnprovenIdentity uncertain(HasMetadata live,String reason) {
        return new SnapshotAutomationOperations.UnprovenIdentity("需运维核对 "+live.getKind()+" "
                +live.getMetadata().getNamespace()+"/"+live.getMetadata().getName()+" (UID "+live.getMetadata().getUid()
                +")；"+reason+"，已保留资源");
    }
}
