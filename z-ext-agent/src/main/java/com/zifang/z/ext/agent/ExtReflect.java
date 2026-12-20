package com.zifang.z.ext.agent;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 目标 JVM 内 z-ext 注册表的纯反射访问。
 * <p>
 * agent 不捆绑 z-ext 任何类（否则与目标进程自己的 ClassLoader 冲突），
 * 所有操作都定位到目标进程已加载的 {@code ExtRegistry} 后反射调用。
 */
final class ExtReflect {

    static final String REGISTRY_CLASS = "com.zifang.z.ext.core.registry.ExtRegistry";
    static final String MOCK_SPEC_CLASS = "com.zifang.z.ext.mock.MockSpec";
    static final String MOCK_FACTORY_CLASS = "com.zifang.z.ext.mock.MockExtImplFactory";
    static final String PROXY_FACTORY_CLASS = "com.zifang.z.ext.core.proxy.ExtProxyFactory";

    private final Class<?> registry;

    ExtReflect(Class<?> registry) {
        this.registry = registry;
    }

    static ExtReflect find(java.lang.instrument.Instrumentation inst) {
        Class<?> best = null;
        int bestPoints = -1;
        if (inst != null) {
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (c.getName().equals(REGISTRY_CLASS)) {
                    int points = 0;
                    try {
                        Object m = c.getMethod("getAllPoints").invoke(null);
                        if (m instanceof Map<?, ?> map) {
                            points = map.size();
                        }
                    } catch (Throwable ignored) {
                        // 无法读取规模时按 0 计
                    }
                    if (points > bestPoints) {
                        best = c;
                        bestPoints = points;
                    }
                }
            }
        }
        if (best == null) {
            for (ClassLoader cl : candidateLoaders()) {
                try {
                    Class<?> c = Class.forName(REGISTRY_CLASS, false, cl);
                    best = c;
                    break;
                } catch (Throwable ignored) {
                    // try next
                }
            }
        }
        return best == null ? null : new ExtReflect(best);
    }

    private static List<ClassLoader> candidateLoaders() {
        List<ClassLoader> out = new ArrayList<>();
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) {
            out.add(tccl);
        }
        ClassLoader sys = ClassLoader.getSystemClassLoader();
        if (sys != null && sys != tccl) {
            out.add(sys);
        }
        return out;
    }

    Class<?> registry() {
        return registry;
    }

    ClassLoader zextClassLoader() {
        return registry.getClassLoader();
    }

    Class<?> zextClass(String name) throws ClassNotFoundException {
        ClassLoader cl = registry.getClassLoader();
        if (cl != null) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
                // fall through
            }
        }
        try {
            return Class.forName(name, false, Thread.currentThread().getContextClassLoader());
        } catch (Throwable ignored) {
            return Class.forName(name, false, ClassLoader.getSystemClassLoader());
        }
    }

    Object callStatic(String method, Class<?>[] sig, Object... args) {
        try {
            Object result = invokeStatic(registry, method, sig, args);
            if (result instanceof Result r) {
                return r.value;
            }
            return result;
        } catch (Throwable t) {
            throw new ExtException(t);
        }
    }

    Object callStaticOn(Class<?> type, String method, Class<?>[] sig, Object... args) {
        try {
            return invokeStatic(type, method, sig, args);
        } catch (Throwable t) {
            throw new ExtException(t);
        }
    }

    Object call(Object target, String method, Class<?>[] sig, Object... args) {
        try {
            return invoke(target, method, sig, args);
        } catch (Throwable t) {
            throw new ExtException(t);
        }
    }

    static Object invokeStatic(Class<?> type, String name, Class<?>[] sig, Object... args) throws Exception {
        Method m = type.getMethod(name, sig);
        try {
            m.setAccessible(true);
        } catch (Throwable ignored) {
            // public static 方法一般无需 setAccessible
        }
        try {
            return m.invoke(null, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() == null ? e : new ExtException(e.getCause());
        }
    }

    static Object invoke(Object target, String name, Class<?>[] sig, Object... args) throws Exception {
        Method m = target.getClass().getMethod(name, sig);
        try {
            m.setAccessible(true);
        } catch (Throwable ignored) {
            // public 方法一般无需 setAccessible
        }
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() == null ? e : new ExtException(e.getCause());
        }
    }

    /** 服务端不把反射包装当成错误：内部统一用它承载 cause */
    static final class Result {
        final Object value;

        Result(Object value) {
            this.value = value;
        }
    }

    /** 反射调用产生的业务异常（取出真实 cause 并原样上抛给命令层） */
    static final class ExtException extends RuntimeException {
        ExtException(Throwable cause) {
            super(cause.getClass().getName() + ": " + cause.getMessage(), cause);
        }
    }
}
