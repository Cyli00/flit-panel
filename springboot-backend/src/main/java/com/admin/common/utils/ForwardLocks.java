package com.admin.common.utils;

/**
 * 按转发 ID 串行化"读取 → 节点操作 → 写库"的整个过程（当前面板是单实例部署）。
 * <p>
 * 用固定数量的分段锁而不是按 ID 建 Map，内存不会随转发数量增长；不同转发落到同一段只会多等一会儿，不影响正确性。
 * 持有本锁时可以再拿端口分配锁，反过来不行。
 */
public final class ForwardLocks {

    private static final int STRIPES = 256;
    private static final Object[] LOCKS = new Object[STRIPES];

    static {
        for (int i = 0; i < STRIPES; i++) {
            LOCKS[i] = new Object();
        }
    }

    private ForwardLocks() {
    }

    public static Object of(Long forwardId) {
        long id = forwardId == null ? 0L : forwardId;
        return LOCKS[(int) Math.floorMod(id, (long) STRIPES)];
    }
}
