package com.jn.harness.sandbox.process;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 源码准备：识别完整类声明并确定主类名；无类声明的代码片段自动包装为 SandboxMain 入口类。
 */
public final class SourcePreparation {

    private static final Pattern PUBLIC_CLASS =
            Pattern.compile("\\bpublic\\s+class\\s+([A-Za-z_$][A-Za-z0-9_$]*)");
    private static final Pattern ANY_CLASS =
            Pattern.compile("\\bclass\\s+([A-Za-z_$][A-Za-z0-9_$]*)");

    public record PreparedSource(String className, String fileName, String sourceCode) {
    }

    private SourcePreparation() {
    }

    public static PreparedSource prepare(String code) {
        Matcher publicMatcher = PUBLIC_CLASS.matcher(code);
        if (publicMatcher.find()) {
            String name = publicMatcher.group(1);
            return new PreparedSource(name, name + ".java", code);
        }
        Matcher anyMatcher = ANY_CLASS.matcher(code);
        if (anyMatcher.find()) {
            String name = anyMatcher.group(1);
            String promoted = code.replaceFirst("\\bclass\\s+" + Pattern.quote(name) + "\\b",
                    "public class " + name);
            return new PreparedSource(name, name + ".java", promoted);
        }
        String wrapped = "public class SandboxMain {\n"
                + "    public static void main(String[] args) throws Exception {\n"
                + code + "\n"
                + "    }\n"
                + "}\n";
        return new PreparedSource("SandboxMain", "SandboxMain.java", wrapped);
    }
}
