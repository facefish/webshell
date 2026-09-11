package org.webshell.service;

import org.junit.jupiter.api.Test;
import org.webshell.domain.HostEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 主机 CSV 解析/校验（F10.1/F10.2）：BOM/CRLF/引号规则与逐行字段校验。 */
class HostCsvTest {

    private static final String HEAD = HostCsv.HEADER + "\r\n";

    @Test
    void parseStripsBomAndAcceptsCrLfAndLf() {
        String csv = "﻿" + HEAD
                + "web1,10.0.0.1,22,root,PASSWORD,grp,note\r\n"
                + "web2,10.0.0.2,2222,admin,KEY,,\n";
        List<String[]> rows = HostCsv.parse(csv, 500);
        assertEquals(3, rows.size());
        assertArrayEquals(new String[]{"web2", "10.0.0.2", "2222", "admin", "KEY", "", ""},
                rows.get(2));
    }

    @Test
    void parseHonorsQuotedFieldsWithCommaQuoteAndNewline() {
        String csv = HEAD + "\"na,me\",\"host\"\"x\",22,u,PASSWORD,g,\"line1\nline2\"\r\n";
        List<String[]> rows = HostCsv.parse(csv, 500);
        String[] f = rows.get(1);
        assertEquals("na,me", f[0]);
        assertEquals("host\"x", f[1], "引号内引号按 RFC 4180 翻倍转义");
        assertEquals("line1\nline2", f[6]);
    }

    @Test
    void parseSkipsBlankLines() {
        String csv = HEAD + "\r\nweb1,h1,22,root,PASSWORD,,\r\n\r\n\r\n";
        assertEquals(2, HostCsv.parse(csv, 500).size());
    }

    @Test
    void headerMismatchRejected() {
        assertThrows(IllegalArgumentException.class, () -> HostCsv.parse("a,b,c,d,e,f,g\r\n", 500));
        assertThrows(IllegalArgumentException.class, () -> HostCsv.parse("", 500));
        // 引号内换行导致表头断裂也应拒绝
        assertThrows(IllegalArgumentException.class,
                () -> HostCsv.parse("name,hostname,port,\"ssh\nuser\",auth_type,group_name,remark\r\n", 500));
    }

    @Test
    void unterminatedQuoteRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> HostCsv.parse(HEAD + "a,h,22,u,PASSWORD,,\"open\r\n", 500));
    }

    @Test
    void rowLimitEnforced() {
        String csv = HEAD + "a,h1,22,u,PASSWORD,,\r\nb,h2,22,u,PASSWORD,,\r\nc,h3,22,u,PASSWORD,,\r\n";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> HostCsv.parse(csv, 2));
        assertTrue(e.getMessage().contains("上限"));
    }

    @Test
    void rowValidationDefaultsAndBounds() {
        // 空 port 默认 22、空 auth_type 默认 PASSWORD
        HostCsv.Row r = HostCsv.parseRow(new String[]{"n", "h", "", "u", "", "", ""});
        assertEquals(22, r.port());
        assertEquals(HostEntity.AuthType.PASSWORD, r.authType());
        assertEquals("", r.groupName());
        assertEquals("", r.remark());

        assertRowFails(new String[]{"", "h", "22", "u", "", "", ""}, "名称");
        assertRowFails(new String[]{"n", "", "22", "u", "", "", ""}, "地址");
        assertRowFails(new String[]{"n", "h", "22", "", "", "", ""}, "用户名");
        assertRowFails(new String[]{"n", "h", "abc", "u", "", "", ""}, "端口");
        assertRowFails(new String[]{"n", "h", "70000", "u", "", "", ""}, "端口");
        assertRowFails(new String[]{"n", "h", "22", "u", "TOKEN", "", ""}, "认证类型");
        assertRowFails(new String[]{"n", "h", "22", "u", "PASSWORD", "", "x".repeat(513)}, "备注");
        assertRowFails(new String[]{"n", "h", "22", "u"}, "列数");
    }

    @Test
    void rowLineEscapesAndRoundTrips() {
        HostEntity h = new HostEntity();
        h.setName("含,逗号");
        h.setHostname("h1");
        h.setPort(2222);
        h.setSshUsername("root");
        h.setAuthType(HostEntity.AuthType.KEY);
        h.setGroupName("g");
        h.setRemark("备注\"引号\"换行\n第二行");
        String line = HostCsv.rowLine(h);
        assertTrue(line.startsWith("\"含,逗号\""));
        assertTrue(line.contains("\"备注\"\"引号\"\"换行\n第二行\""));

        // 导出行可被完整解析回同一实体字段（round-trip）
        List<String[]> rows = HostCsv.parse(HEAD + line + "\r\n", 500);
        HostCsv.Row r = HostCsv.parseRow(rows.get(1));
        assertEquals(h.getName(), r.name());
        assertEquals(h.getHostname(), r.hostname());
        assertEquals(h.getPort(), r.port());
        assertEquals(h.getSshUsername(), r.sshUsername());
        assertEquals(h.getAuthType(), r.authType());
        assertEquals(h.getRemark(), r.remark());
    }

    /** v0.6.1 公式注入防护：危险前缀字段导出带 ' 前缀，导入剥除后 round-trip 无损 */
    @Test
    void formulaPrefixEscapedAndRoundTrips() {
        for (String dangerous : new String[]{"=HYPERLINK(\"http://x\")", "+1+1", "-2+3", "@SUM(A1)", "'引号开头"}) {
            HostEntity h = new HostEntity();
            h.setName(dangerous);
            h.setHostname("h");
            h.setPort(22);
            h.setSshUsername("u");
            h.setAuthType(HostEntity.AuthType.PASSWORD);
            h.setRemark(dangerous);
            String line = HostCsv.rowLine(h);
            // 含引号/逗号的危险字段会被 RFC4180 再包裹一层，' 防护前缀始终在字段最前
            assertTrue(line.startsWith("'") || line.startsWith("\"'"),
                    "危险前缀字段应加 ' 防护: " + line);

            HostCsv.Row r = HostCsv.parseRow(HostCsv.parse(HEAD + line + "\r\n", 500).get(1));
            assertEquals(dangerous, r.name(), "导入应剥掉防护前缀还原原值: " + dangerous);
            assertEquals(dangerous, r.remark());
        }
    }

    /** v0.6.1：普通字段（无危险前缀）导出不加前缀，导入不误剥 */
    @Test
    void plainFieldsUnaffectedByFormulaGuard() {
        assertEquals("normal", HostCsv.escape("normal"));
        assertEquals("", HostCsv.escape(""));
        HostCsv.Row r = HostCsv.parseRow(new String[]{"主机A", "10.0.0.1", "22", "root", "PASSWORD", "g", "正常备注"});
        assertEquals("主机A", r.name());
        assertEquals("正常备注", r.remark());
    }

    private void assertRowFails(String[] f, String expectKeyword) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> HostCsv.parseRow(f));
        assertTrue(e.getMessage().contains(expectKeyword), "错误信息应包含「" + expectKeyword + "」: " + e.getMessage());
    }
}
