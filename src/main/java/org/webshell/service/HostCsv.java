package org.webshell.service;

import org.webshell.domain.HostEntity;

import java.util.ArrayList;
import java.util.List;

/**
 * 主机 CSV 格式（F10.1/F10.2）：导出列固定为 HEADER，导入按同一格式解析。
 * 纯函数、无 Spring 依赖；凭据永不进入 CSV（S18）。
 */
public final class HostCsv {

    public static final String HEADER = "name,hostname,port,ssh_username,auth_type,group_name,remark";

    public record Row(String name, String hostname, int port, String sshUsername,
                      HostEntity.AuthType authType, String groupName, String remark) {}

    private HostCsv() {}

    /**
     * 解析整份 CSV 文本（剥 BOM、RFC 4180 引号规则、容忍 \r\n / \n / \r）。
     * 返回全部记录（含表头）；表头不匹配或数据行超限抛 IllegalArgumentException（整单 400）。
     */
    public static List<String[]> parse(String csv, int maxRows) {
        String s = csv == null ? "" : csv;
        if (s.startsWith("\uFEFF")) s = s.substring(1);

        List<String[]> records = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        boolean rowHasContent = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '"') { cur.append('"'); i++; }
                    else inQuotes = false;
                } else {
                    cur.append(c);
                }
            } else if (c == '"' && cur.length() == 0) {
                inQuotes = true;
                rowHasContent = true;
            } else if (c == ',') {
                fields.add(cur.toString());
                cur.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                endRecord(records, fields, cur, rowHasContent);
                rowHasContent = false;
            } else {
                cur.append(c);
                rowHasContent = true;
            }
        }
        if (inQuotes) throw new IllegalArgumentException("CSV 存在未闭合的引号");
        endRecord(records, fields, cur, rowHasContent); // 末行无换行符的收尾

        if (records.isEmpty()) throw new IllegalArgumentException("CSV 为空（首行应为表头 " + HEADER + "）");
        String[] header = records.get(0);
        if (header.length != 7 || !HEADER.equalsIgnoreCase(String.join(",", header))) {
            throw new IllegalArgumentException("表头不匹配：应为 " + HEADER + "（导出的 CSV 即模板）");
        }
        if (records.size() - 1 > maxRows) {
            throw new IllegalArgumentException("数据行 " + (records.size() - 1) + " 超过单次上限 " + maxRows);
        }
        return records;
    }

    private static void endRecord(List<String[]> records, List<String> fields, StringBuilder cur, boolean rowHasContent) {
        fields.add(cur.toString());
        cur.setLength(0);
        if (rowHasContent || fields.size() > 1) records.add(fields.toArray(new String[0]));
        fields.clear();
    }

    /** 单行字段校验（非法抛带原因的 IllegalArgumentException，由调用方转为逐行报告） */
    public static Row parseRow(String[] f) {
        if (f.length != 7) throw new IllegalArgumentException("列数错误：应为 7 列，实际 " + f.length + " 列");
        String name = stripFormulaPrefix(f[0].trim());
        String hostname = stripFormulaPrefix(f[1].trim());
        String portStr = f[2].trim();
        String username = stripFormulaPrefix(f[3].trim());
        String authStr = f[4].trim();
        String group = stripFormulaPrefix(f[5].trim());
        String remark = f[6] == null ? "" : stripFormulaPrefix(f[6].trim());

        if (name.isEmpty()) throw new IllegalArgumentException("名称不能为空");
        if (name.length() > 128) throw new IllegalArgumentException("名称过长（≤128）");
        if (hostname.isEmpty()) throw new IllegalArgumentException("主机地址不能为空");
        if (hostname.length() > 255) throw new IllegalArgumentException("主机地址过长（≤255）");
        int port = 22;
        if (!portStr.isEmpty()) {
            try {
                port = Integer.parseInt(portStr);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("端口不是数字: " + portStr);
            }
        }
        if (port <= 0 || port > 65535) throw new IllegalArgumentException("端口非法: " + port);
        if (username.isEmpty()) throw new IllegalArgumentException("SSH 用户名不能为空");
        if (username.length() > 64) throw new IllegalArgumentException("SSH 用户名过长（≤64）");
        HostEntity.AuthType authType = HostEntity.AuthType.PASSWORD;
        if (!authStr.isEmpty()) {
            try {
                authType = HostEntity.AuthType.valueOf(authStr.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("认证类型必须为 PASSWORD 或 KEY: " + authStr);
            }
        }
        if (group.length() > 64) throw new IllegalArgumentException("分组过长（≤64）");
        if (remark.length() > 512) throw new IllegalArgumentException("备注过长（≤512）");
        return new Row(name, hostname, port, username, authType, group, remark);
    }

    /**
     * RFC 4180 转义：含逗号/引号/换行的字段加引号包裹，内部引号翻倍。
     * v0.6.1 公式注入防护（与审计导出 SessionController.csvEsc 同一策略）：
     * 以 = + - @ TAB 或 ' 开头的字段先加 ' 前缀（Excel 约定），防止导出文件在 Excel/WPS 中执行公式；
     * 导入端 stripFormulaPrefix 剥掉单个前导 '，导出→再导入 round-trip 无损。
     */
    public static String escape(String v) {
        String s = v == null ? "" : v;
        if (!s.isEmpty() && (s.charAt(0) == '=' || s.charAt(0) == '+' || s.charAt(0) == '-'
                || s.charAt(0) == '@' || s.charAt(0) == '\t' || s.charAt(0) == '\'')) {
            s = "'" + s;
        }
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    /** 实体 → 一行 CSV（顺序与 HEADER 一致） */
    public static String rowLine(HostEntity h) {
        return String.join(",",
                escape(h.getName()), escape(h.getHostname()), String.valueOf(h.getPort()),
                escape(h.getSshUsername()), h.getAuthType().name(),
                escape(h.getGroupName() == null ? "" : h.getGroupName()),
                escape(h.getRemark() == null ? "" : h.getRemark()));
    }

    /** v0.6.6：导出投影 → 一行 CSV（与实体版逐列一致；导出路径改走 findAllForExport，
     *  不再整表加载含 secret_cipher LOB 的实体） */
    public static String rowLine(org.webshell.domain.HostExportRow r) {
        return String.join(",",
                escape(r.name()), escape(r.hostname()), String.valueOf(r.port()),
                escape(r.sshUsername()), r.authType().name(),
                escape(r.groupName() == null ? "" : r.groupName()),
                escape(r.remark() == null ? "" : r.remark()));
    }

    /** 剥掉单个前导 '（Excel 约定）：escape 的公式防护前缀，保证导出→再导入 round-trip 无损 */
    private static String stripFormulaPrefix(String s) {
        return !s.isEmpty() && s.charAt(0) == '\'' ? s.substring(1) : s;
    }
}
