package com.zifang.z.ext.agent;

import com.zifang.z.ext.annotation.ExtImplType;
import com.zifang.z.ext.core.registry.ExtImplDefinition;
import com.zifang.z.ext.core.registry.ExtPointDefinition;
import com.zifang.z.ext.core.registry.ExtRegistry;

/**
 * z-ext-agent 端到端测试 fixture：在目标 JVM 里注册一个扩展点 + 两个实现。
 */
public final class FixtureExtHost {

    public interface Greeter {
        String hello(String name);
    }

    public static final class PlatformGreeter implements Greeter {
        @Override
        public String hello(String name) {
            return "platform," + name;
        }
    }

    public static final class CustomGreeter implements Greeter {
        @Override
        public String hello(String name) {
            return "custom," + name;
        }
    }

    public static void main(String[] args) throws Exception {
        ExtPointDefinition point = new ExtPointDefinition("greeter", Greeter.class);
        ExtRegistry.registerPoint(point);
        ExtImplDefinition platform = new ExtImplDefinition("greeter", "platformGreeter", PlatformGreeter.class);
        platform.setType(ExtImplType.PLATFORM);
        platform.setEnabled(true);
        ExtRegistry.registerImpl(platform);
        ExtImplDefinition custom = new ExtImplDefinition("greeter", "customGreeter", CustomGreeter.class);
        custom.setType(ExtImplType.CUSTOM);
        custom.setEnabled(true);
        custom.setOrder(10);
        ExtRegistry.registerImpl(custom);
        System.out.println("READY pid=" + ProcessHandle.current().pid());
        System.out.flush();
        while (true) {
            Thread.sleep(200);
        }
    }
}
