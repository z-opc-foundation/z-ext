package com.zifang.z.ext.agent;

/** 热替换集成测试目标：方法体可变、结构不可变（redefine 约束） */
public class ModifiableTarget {

    public String value() {
        return "v1";
    }
}
