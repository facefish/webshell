package org.webshell.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.webshell.config.AppProperties;
import org.webshell.domain.HostEntity;
import org.webshell.repo.HostRepo;
import org.webshell.security.AppUserDetails;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;

/**
 * 主机批量操作（F10，v0.5）：CSV 导出/导入（S18：凭据永不进出 CSV）与批量连通性巡检。
 * 设计详见 docs/设计方案-v0.5-主机导入导出与巡检.md。
 */
@Service
public class HostBulkService {

    private final HostRepo hostRepo;
    private final HostService hostService;
    private final AuditService auditService;
    private final AppProperties props;

    public HostBulkService(HostRepo hostRepo, HostService hostService, AuditService auditService,
                           AppProperties props) {
        this.hostRepo = hostRepo;
        this.hostService = hostService;
        this.auditService = auditService;
        this.props = props;
    }

    // ---------- 导出（F10.1） ----------

    /** 全量主机清单 CSV（UTF-8 带 BOM + CRLF，Excel 友好）；仅 ADMIN。
     *  v0.6.6：改走 findAllForExport 投影（仅导出列）——原先 findAll() 整表加载实体，
     *  连带每台主机的 secret_cipher LOB，而 CSV 本就不含凭据（S18）。 */
    public byte[] exportCsv(AppUserDetails user) {
        if (!user.isAdmin()) throw new SecurityException("仅管理员可导出主机清单");
        List<org.webshell.domain.HostExportRow> all = hostRepo.findAllForExport();
        StringBuilder sb = new StringBuilder("\uFEFF").append(HostCsv.HEADER).append("\r\n");
        for (org.webshell.domain.HostExportRow h : all) sb.append(HostCsv.rowLine(h)).append("\r\n");
        auditService.log(user, "HOST_EXPORT", "导出主机清单 " + all.size() + " 条（不含凭据）");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---------- 导入（F10.2） ----------

    public record RowReport(int line, boolean ok, String action /* CREATE|UPDATE */, String reason) {}

    public record ImportReport(int total, int okCount, int errorCount, int createCount, int updateCount,
                               boolean applied, List<RowReport> rows) {}

    /**
     * CSV 导入：dryRun 只校验出报告；应用时对 OK 行 upsert——
     * CREATE 空凭据占位（导入后逐台补填），UPDATE 只更新非凭据字段（hostname/port/username 是匹配键）。
     */
    @Transactional
    public ImportReport importCsv(AppUserDetails user, String csv, boolean dryRun) {
        if (!user.isAdmin()) throw new SecurityException("仅管理员可导入主机");
        List<String[]> records = HostCsv.parse(csv, props.getHosts().getMaxImportRows());

        List<RowReport> rows = new ArrayList<>();
        record Planned(HostCsv.Row row, HostEntity existing) {}
        List<Planned> planned = new ArrayList<>();
        Set<String> seenInFile = new HashSet<>();
        int createCount = 0, updateCount = 0;

        int line = 1; // 表头
        for (String[] f : records.subList(1, records.size())) {
            line++;
            try {
                HostCsv.Row r = HostCsv.parseRow(f);
                String key = r.hostname().toLowerCase(Locale.ROOT) + "|" + r.port() + "|"
                        + r.sshUsername().toLowerCase(Locale.ROOT);
                if (!seenInFile.add(key)) throw new IllegalArgumentException("文件内重复（地址+端口+用户名相同）");
                // v0.6.1：同键主机多于一台时无法确定更新目标，报行级错误（原 Optional 查询抛 500）
                java.util.List<HostEntity> matches = hostRepo
                        .findAllByHostnameAndPortAndSshUsernameAllIgnoreCase(r.hostname(), r.port(), r.sshUsername());
                if (matches.size() > 1) {
                    throw new IllegalArgumentException("库内存在 " + matches.size()
                            + " 台同键主机（地址+端口+用户名相同），无法确定更新目标，请先处理重复主机");
                }
                HostEntity existing = matches.isEmpty() ? null : matches.get(0);
                String reason = null;
                if (existing != null) {
                    updateCount++;
                    if (existing.getAuthType() != r.authType()) {
                        reason = "认证类型 " + existing.getAuthType() + "→" + r.authType()
                                + "（凭据不随导入变更，请重填）";
                    }
                } else {
                    createCount++;
                }
                planned.add(new Planned(r, existing));
                rows.add(new RowReport(line, true, existing == null ? "CREATE" : "UPDATE", reason));
            } catch (IllegalArgumentException e) {
                rows.add(new RowReport(line, false, null, e.getMessage()));
            }
        }

        int errorCount = rows.size() - planned.size();
        if (!dryRun && !planned.isEmpty()) {
            for (Planned p : planned) {
                HostCsv.Row r = p.row();
                if (p.existing() == null) {
                    hostService.create(user, r.name(), r.hostname(), r.port(), r.sshUsername(),
                            r.authType(), null, null, true, r.groupName(), r.remark(), null);
                } else {
                    HostEntity h = p.existing();
                    h.setName(r.name());
                    h.setAuthType(r.authType());
                    h.setGroupName(r.groupName());
                    h.setRemark(r.remark());
                    hostRepo.save(h);
                }
            }
            auditService.log(user, "HOST_IMPORT", "导入主机：共 " + rows.size() + " 行，新建 " + createCount
                    + "、更新 " + updateCount + "、失败 " + errorCount);
        }
        return new ImportReport(rows.size(), planned.size(), errorCount, createCount, updateCount,
                !dryRun, rows);
    }

    // ---------- 批量连通性巡检（F10.3） ----------

    public record CheckResult(long hostId, String name, boolean ok, String error, long durationMs) {}

    /** 对所选主机并发执行连通性测试（与单台「测试」同一链路），结果回填 last_check_* */
    public List<CheckResult> check(AppUserDetails user, List<Long> hostIds) {
        if (hostIds == null || hostIds.isEmpty()) throw new IllegalArgumentException("请先勾选要巡检的主机");
        Set<Long> ids = new LinkedHashSet<>(hostIds);
        int limit = props.getHosts().getCheckBatchLimit();
        if (ids.size() > limit) throw new IllegalArgumentException("单次最多巡检 " + limit + " 台主机");

        Semaphore permits = new Semaphore(Math.max(1, props.getHosts().getCheckConcurrency()));
        List<CheckResult> out = Collections.synchronizedList(new ArrayList<>());
        List<Thread> workers = new ArrayList<>();
        for (Long id : ids) {
            workers.add(Thread.ofVirtual().start(() -> out.add(checkOne(user, id, permits))));
        }
        for (Thread t : workers) {
            try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }

        long up = out.stream().filter(CheckResult::ok).count();
        auditService.log(user, "HOST_CHECK", "批量巡检 " + out.size() + " 台主机：UP " + up
                + "、DOWN " + (out.size() - up));
        return out.stream().sorted(java.util.Comparator.comparingLong(CheckResult::hostId)).toList();
    }

    private CheckResult checkOne(AppUserDetails user, Long id, Semaphore permits) {
        HostEntity host;
        try {
            host = hostService.getVisibleHost(id, user);
        } catch (Exception e) {
            return new CheckResult(id, "#" + id, false, e.getMessage(), 0);
        }
        long start = System.currentTimeMillis();
        boolean ok;
        String error = null;
        try {
            permits.acquire();
            try {
                // v0.6.6：test(host) 已鉴权重载——原先 test(user,id) 内部再做一次
                // getVisibleHost + findById，每台主机多两次查询
                HostService.TestResult r = hostService.test(host);
                ok = r.ok();
                if (!ok) error = r.error();
            } finally {
                permits.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CheckResult(id, host.getName(), false, "巡检被中断",
                    System.currentTimeMillis() - start);
        }
        hostService.recordCheck(id, ok);
        return new CheckResult(id, host.getName(), ok, error, System.currentTimeMillis() - start);
    }
}
