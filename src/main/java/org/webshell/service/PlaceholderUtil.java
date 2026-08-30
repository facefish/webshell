package org.webshell.service;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 命令占位符 {{var}} 解析与填充（F5.2）：所有占位符必填，原样替换不做 shell 转义。 */
public final class PlaceholderUtil {

    private static final Pattern P = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.\\-\\u4e00-\\u9fa5]+)\\s*\\}\\}");

    private PlaceholderUtil() {}

    /** 按出现顺序去重返回占位符名 */
    public static Set<String> names(String content) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = P.matcher(content);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    /** 填充；缺少变量抛 IllegalArgumentException */
    public static String render(String content, Map<String, String> vars) {
        Set<String> required = names(content);
        for (String name : required) {
            if (vars == null || vars.get(name) == null || vars.get(name).isEmpty()) {
                throw new IllegalArgumentException("占位符 {{" + name + "}} 未填写");
            }
        }
        Matcher m = P.matcher(content);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(vars.get(m.group(1))));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
