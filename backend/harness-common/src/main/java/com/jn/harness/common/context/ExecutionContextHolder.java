package com.jn.harness.common.context;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 执行上下文的线程级持有者。每次执行通过 {@link #runWith} / {@link #callWith} 绑定上下文，
 * 退出后恢复先前值，保证上下文不会泄漏到其他执行或线程。
 */
public final class ExecutionContextHolder {

    private static final ThreadLocal<ExecutionContext> CURRENT = new ThreadLocal<>();

    private ExecutionContextHolder() {
    }

    /**
     * 把执行上下文绑定到当前线程，覆盖该线程原有的上下文。
     * 直接调用不会自动恢复或清理，需由调用方在结束后显式调用 {@link #clear()}；
     * 常规场景应优先使用 {@link #runWith} / {@link #callWith}。
     */
    public static void set(ExecutionContext context) {
        CURRENT.set(context);
    }

    /**
     * 获取当前线程绑定的执行上下文，未绑定时返回 {@link Optional#empty()}。
     * 适用于上下文可选的场景，由调用方自行判空；强依赖上下文时使用 {@link #require()}。
     */
    public static Optional<ExecutionContext> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /**
     * 获取当前线程绑定的执行上下文，未绑定时直接抛出 {@link IllegalStateException}。
     * 适用于强制要求上下文存在的场景（如租户隔离、权限校验、审计），避免静默使用空上下文。
     */
    public static ExecutionContext require() {
        ExecutionContext ctx = CURRENT.get();
        if (ctx == null) {
            throw new IllegalStateException("当前线程未绑定执行上下文");
        }
        return ctx;
    }

    /**
     * 清除当前线程绑定的执行上下文，防止线程池复用线程时上下文泄漏到后续任务。
     * 与手动 {@link #set} 配对使用。
     */
    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 在指定上下文中执行无返回值动作。执行前绑定上下文，执行结束后（含异常路径）
     * 恢复为原先的上下文，原先为空时则移除，确保上下文不泄漏。支持嵌套调用。
     */
    public static void runWith(ExecutionContext context, Runnable action) {
        ExecutionContext previous = CURRENT.get();
        CURRENT.set(context);
        try {
            action.run();
        } finally {
            restore(previous);
        }
    }

    /**
     * 在指定上下文中执行有返回值逻辑并返回其结果。绑定与恢复语义同 {@link #runWith}，
     * 适用于需要返回上下文相关结果的场景（如鉴权结果、查询结果）。
     */
    public static <T> T callWith(ExecutionContext context, Supplier<T> action) {
        ExecutionContext previous = CURRENT.get();
        CURRENT.set(context);
        try {
            return action.get();
        } finally {
            restore(previous);
        }
    }

    private static void restore(ExecutionContext previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
