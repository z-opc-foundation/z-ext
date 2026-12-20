package com.zifang.z.ext.agent;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 在目标 JVM 内执行的 ext 命令实现：只访问 {@link ExtReflect} 暴露的反射句柄，
 * 不依赖 z-ext 任何编译期类型。返回统一为可序列化 Map，由 {@link ExtAgentServer} 转 JSON 下发。
 */
final class ExtAgentCommands {

    private final java.lang.instrument.Instrumentation inst;
    private final ClassCommands classCommands;
    private volatile ExtReflect ext;

    ExtAgentCommands(java.lang.instrument.Instrumentation inst, ExtReflect initial) {
        this.inst = inst;
        this.ext = initial;
        this.classCommands = new ClassCommands(inst);
    }

    Map<String, Object> handle(String command) {
        try {
            List<String> tokens = tokenize(command);
            if (tokens.isEmpty()) {
                return error("命令为空");
            }
            String name = tokens.get(0);
            List<String> args = tokens.subList(1, tokens.size());
            // 类级命令（sc/jad/mc/redefine/history/rollback）不依赖 z-ext 是否加载
            if (Set.of("sc", "jad", "mc", "redefine", "history", "rollback").contains(name)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("data", classCommands.handle(name, args));
                return out;
            }
            if (ext == null) {
                ext = ExtReflect.find(inst);
            }
            if (ext == null) {
                return error("目标 JVM 未加载 z-ext（找不到 " + ExtReflect.REGISTRY_CLASS + "），无法使用 ext 命令");
            }
            Map<String, Object> data = switch (name) {
                case "list" -> list();
                case "show" -> show(args);
                case "active" -> active(args);
                case "deactivate" -> deactivate(args);
                case "enable" -> enable(args);
                case "mock" -> mock(args);
                case "unregister" -> unregister(args);
                case "invoke" -> invoke(args);
                case "reset-mocks" -> resetMocks();
                default -> throw new IllegalArgumentException(
                        "未知子命令: " + name + "（支持 list/show/active/deactivate/enable/mock/unregister/invoke/reset-mocks"
                                + " | 类级命令 sc/jad/mc/redefine/history/rollback）");
            };
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("data", data);
            return out;
        } catch (ExtReflect.ExtException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return error(cause.getClass().getName() + ": " + cause.getMessage());
        } catch (Throwable t) {
            return error(t.getClass().getName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
        }
    }

    // ---------------------------------------------------------------- 子命令

    private Map<String, Object> list() {
        Map<?, ?> points = (Map<?, ?>) ext.callStatic("getAllPoints", new Class<?>[0]);
        List<Map<String, Object>> list = new ArrayList<>();
        if (points != null) {
            for (Map.Entry<?, ?> entry : points.entrySet()) {
                String point = String.valueOf(entry.getKey());
                Object def = entry.getValue();
                List<?> impls = (List<?>) ext.callStatic("getImplementations",
                        new Class<?>[]{String.class}, point);
                String active = (String) ext.callStatic("getActiveImpl",
                        new Class<?>[]{String.class}, point);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("point", point);
                item.put("type", String.valueOf(ext.call(def, "getType", new Class<?>[0])));
                item.put("interfaceClass", ifaceName(def));
                item.put("implCount", impls == null ? 0 : impls.size());
                item.put("active", active);
                list.add(item);
            }
        }
        list.sort(Comparator.comparing(m -> String.valueOf(m.get("point"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", list.size());
        out.put("points", list);
        return out;
    }

    private Map<String, Object> show(List<String> args) {
        if (args.isEmpty()) {
            throw new IllegalArgumentException("用法: show <point>");
        }
        String point = args.get(0);
        Object def = ext.callStatic("getPoint", new Class<?>[]{String.class}, point);
        if (def == null) {
            throw new IllegalArgumentException("扩展点不存在: " + point);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("point", point);
        out.put("type", String.valueOf(ext.call(def, "getType", new Class<?>[0])));
        out.put("version", String.valueOf(ext.call(def, "getVersion", new Class<?>[0])));
        out.put("interfaceClass", ifaceName(def));
        Object desc = ext.call(def, "getDescription", new Class<?>[0]);
        out.put("description", desc == null ? null : String.valueOf(desc));
        String active = (String) ext.callStatic("getActiveImpl", new Class<?>[]{String.class}, point);
        out.put("active", active);
        List<?> impls = (List<?>) ext.callStatic("getImplementations", new Class<?>[]{String.class}, point);
        List<Map<String, Object>> views = new ArrayList<>();
        if (impls != null) {
            for (Object impl : impls) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("name", ext.call(impl, "getName", new Class<?>[0]));
                v.put("type", String.valueOf(ext.call(impl, "getType", new Class<?>[0])));
                v.put("enabled", ext.call(impl, "isEnabled", new Class<?>[0]));
                v.put("order", ext.call(impl, "getOrder", new Class<?>[0]));
                v.put("weight", ext.call(impl, "getWeight", new Class<?>[0]));
                v.put("implClass", implClassName(impl));
                Object cond = ext.call(impl, "getCondition", new Class<?>[0]);
                v.put("condition", cond == null ? null : String.valueOf(cond));
                Object instance = ext.call(impl, "getInstance", new Class<?>[0]);
                v.put("hasInstance", instance != null);
                views.add(v);
            }
        }
        out.put("implementations", views);
        return out;
    }

    private Map<String, Object> active(List<String> args) {
        if (args.size() < 2) {
            throw new IllegalArgumentException("用法: active <point> <implName>");
        }
        String point = args.get(0);
        String impl = args.get(1);
        if (ext.callStatic("getPoint", new Class<?>[]{String.class}, point) == null) {
            throw new IllegalArgumentException("扩展点不存在: " + point);
        }
        boolean exists = false;
        for (Object o : (List<?>) ext.callStatic("getImplementations", new Class<?>[]{String.class}, point)) {
            if (impl.equals(ext.call(o, "getName", new Class<?>[0]))) {
                exists = true;
                break;
            }
        }
        if (!exists) {
            throw new IllegalArgumentException("该扩展点下无此实现: " + impl);
        }
        ext.callStatic("setActiveImpl", new Class<?>[]{String.class, String.class}, point, impl);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("point", point);
        out.put("impl", impl);
        return out;
    }

    private Map<String, Object> deactivate(List<String> args) {
        if (args.isEmpty()) {
            throw new IllegalArgumentException("用法: deactivate <point>");
        }
        String point = args.get(0);
        if (ext.callStatic("getPoint", new Class<?>[]{String.class}, point) == null) {
            throw new IllegalArgumentException("扩展点不存在: " + point);
        }
        Object store = ext.callStatic("getActiveImplStore", new Class<?>[0]);
        ext.call(store, "removeActiveImpl", new Class<?>[]{String.class}, point);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("point", point);
        return out;
    }

    private Map<String, Object> enable(List<String> args) {
        if (args.size() < 3) {
            throw new IllegalArgumentException("用法: enable <point> <implName> <true|false>");
        }
        String point = args.get(0);
        String implName = args.get(1);
        boolean enabled = Boolean.parseBoolean(args.get(2));
        Object found = findImpl(point, implName);
        if (found == null) {
            throw new IllegalArgumentException("实现不存在: " + point + " / " + implName);
        }
        ext.call(found, "setEnabled", new Class<?>[]{boolean.class}, enabled);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("point", point);
        out.put("impl", implName);
        out.put("enabled", enabled);
        return out;
    }

    private Map<String, Object> unregister(List<String> args) {
        if (args.size() < 2) {
            throw new IllegalArgumentException("用法: unregister <point> <implName>");
        }
        String point = args.get(0);
        String implName = args.get(1);
        Object removed = ext.callStatic("unregisterImpl",
                new Class<?>[]{String.class, String.class}, point, implName);
        if (!Boolean.TRUE.equals(removed)) {
            throw new IllegalArgumentException("实现不存在: " + point + " / " + implName);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("point", point);
        out.put("impl", implName);
        return out;
    }

    private Map<String, Object> mock(List<String> args) throws Exception {
        if (args.size() < 4) {
            throw new IllegalArgumentException(
                    "用法: mock <point> <name> return <value> | throw <message> | deny <reason>");
        }
        String point = args.get(0);
        String name = args.get(1);
        String behavior = args.get(2);
        String value = String.join(" ", args.subList(3, args.size())).trim();
        Object def = ext.callStatic("getPoint", new Class<?>[]{String.class}, point);
        if (def == null) {
            throw new IllegalArgumentException("扩展点不存在: " + point);
        }
        Class<?> iface = (Class<?>) ext.call(def, "getInterfaceClass", new Class<?>[0]);
        Class<?> specClass = ext.zextClass(ExtReflect.MOCK_SPEC_CLASS);
        Class<?> factoryClass = ext.zextClass(ExtReflect.MOCK_FACTORY_CLASS);
        Object spec;
        switch (behavior) {
            case "return" -> spec = ExtReflect.invokeStatic(specClass, "returning",
                    new Class<?>[]{String.class, Object.class}, name, value);
            case "throw" -> spec = ExtReflect.invokeStatic(specClass, "throwing",
                    new Class<?>[]{String.class, String.class}, name, value);
            case "deny" -> spec = ExtReflect.invokeStatic(specClass, "denying",
                    new Class<?>[]{String.class, String.class}, name, value);
            default -> throw new IllegalArgumentException(
                    "未知 mock 行为: " + behavior + "（支持 return / throw / deny）");
        }
        Object registered = ExtReflect.invokeStatic(factoryClass, "register",
                new Class<?>[]{String.class, Class.class, specClass}, point, iface, spec);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("point", point);
        out.put("impl", registered);
        out.put("behavior", behavior);
        out.put("value", value);
        return out;
    }

    private Map<String, Object> resetMocks() throws Exception {
        Map<?, ?> points = (Map<?, ?>) ext.callStatic("getAllPoints", new Class<?>[0]);
        List<String> removed = new ArrayList<>();
        if (points != null) {
            for (Object key : points.keySet()) {
                String point = String.valueOf(key);
                List<?> impls = (List<?>) ext.callStatic("getImplementations",
                        new Class<?>[]{String.class}, point);
                if (impls == null) {
                    continue;
                }
                for (Object impl : impls) {
                    String name = (String) ext.call(impl, "getName", new Class<?>[0]);
                    if (isMockImpl(point, impl)) {
                        Object removedFlag = ext.callStatic("unregisterImpl",
                                new Class<?>[]{String.class, String.class}, point, name);
                        if (Boolean.TRUE.equals(removedFlag)) {
                            removed.add(point + ":" + name);
                        }
                    }
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("removed", removed);
        return out;
    }

    private Map<String, Object> invoke(List<String> args) throws Exception {
        if (args.size() < 2) {
            throw new IllegalArgumentException("用法: invoke <point> <method> [args...]");
        }
        String point = args.get(0);
        String methodName = args.get(1);
        Object def = ext.callStatic("getPoint", new Class<?>[]{String.class}, point);
        if (def == null) {
            throw new IllegalArgumentException("扩展点不存在: " + point);
        }
        Class<?> iface = (Class<?>) ext.call(def, "getInterfaceClass", new Class<?>[0]);
        Class<?> proxyFactory = ext.zextClass(ExtReflect.PROXY_FACTORY_CLASS);
        Object proxy = ExtReflect.invokeStatic(proxyFactory, "createProxy",
                new Class<?>[]{String.class}, point);
        List<String> rawArgs = args.subList(2, args.size());
        Method target = null;
        for (Method m : iface.getMethods()) {
            if (m.getName().equals(methodName) && m.getParameterCount() == rawArgs.size()) {
                target = m;
                break;
            }
        }
        if (target == null) {
            throw new IllegalArgumentException("接口 " + iface.getName() + " 上找不到方法: "
                    + methodName + "，参数个数 " + rawArgs.size());
        }
        Class<?>[] paramTypes = target.getParameterTypes();
        Object[] invokeArgs = new Object[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++) {
            invokeArgs[i] = parseArg(paramTypes[i], rawArgs.get(i));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Object result = target.invoke(proxy, invokeArgs);
            out.put("result", result == null ? null : String.valueOf(result));
            out.put("resultType", result == null ? null : result.getClass().getName());
            out.put("thrown", false);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            out.put("thrown", true);
            out.put("exceptionClass", cause.getClass().getName());
            out.put("message", cause.getMessage());
        }
        return out;
    }

    // ---------------------------------------------------------------- 工具

    private Object findImpl(String point, String implName) {
        List<?> impls = (List<?>) ext.callStatic("getImplementations",
                new Class<?>[]{String.class}, point);
        if (impls != null) {
            for (Object o : impls) {
                if (implName.equals(ext.call(o, "getName", new Class<?>[0]))) {
                    return o;
                }
            }
        }
        return null;
    }

    /** mock 实现的结构指纹：implClass 就是扩展点接口本身、instance 是 JDK 动态代理 */
    private boolean isMockImpl(String point, Object impl) throws Exception {
        try {
            Object def = ext.callStatic("getPoint", new Class<?>[]{String.class}, point);
            if (def == null) {
                return false;
            }
            Object iface = ext.call(def, "getInterfaceClass", new Class<?>[0]);
            Object implClass = ext.call(impl, "getImplClass", new Class<?>[0]);
            Object instance = ext.call(impl, "getInstance", new Class<?>[0]);
            return iface != null && iface.equals(implClass)
                    && instance != null
                    && java.lang.reflect.Proxy.isProxyClass(instance.getClass());
        } catch (ExtReflect.ExtException t) {
            return false;
        }
    }

    private String ifaceName(Object pointDef) {
        try {
            Object iface = ext.call(pointDef, "getInterfaceClass", new Class<?>[0]);
            return iface == null ? "?" : ((Class<?>) iface).getName();
        } catch (Throwable t) {
            return "?";
        }
    }

    private String implClassName(Object implDef) {
        try {
            Object cls = ext.call(implDef, "getImplClass", new Class<?>[0]);
            return cls == null ? "?" : ((Class<?>) cls).getName();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static Object parseArg(Class<?> type, String raw) {
        if (type == String.class) return raw;
        if (type == int.class || type == Integer.class) return Integer.parseInt(raw.trim());
        if (type == long.class || type == Long.class) return Long.parseLong(raw.trim());
        if (type == short.class || type == Short.class) return Short.parseShort(raw.trim());
        if (type == byte.class || type == Byte.class) return Byte.parseByte(raw.trim());
        if (type == double.class || type == Double.class) return Double.parseDouble(raw.trim());
        if (type == float.class || type == Float.class) return Float.parseFloat(raw.trim());
        if (type == boolean.class || type == Boolean.class) return Boolean.parseBoolean(raw.trim());
        if (type == char.class || type == Character.class) return raw.isEmpty() ? '\0' : raw.charAt(0);
        throw new IllegalArgumentException("不支持的参数类型: " + type.getName());
    }

    private static List<String> tokenize(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (!cur.isEmpty()) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) {
            out.add(cur.toString());
        }
        return out;
    }

    private static Map<String, Object> error(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", message);
        return out;
    }
}
